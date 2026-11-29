package ai.sota.glass

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * SOTA 4-Layer Model-Agnostic Live Companion Engine for Android (`GeminiLiveSessionManager`)
 *
 * 1. Persistent Stateful WebSocket (`BidiGenerateContent`) to `gemini-3.8-live` (auto-failover `gemini-3.1-flash-live-preview`)
 * 2. Full-Duplex Native Audio (`16kHz PCM` Mic Input with Hardware `AcousticEchoCanceler` + `24kHz PCM` Streaming Audio Output + Sub-20ms Native Barge-in)
 * 3. Continuous `1 FPS` Camera Stream (`640x480`) + On-Demand `1280x960` High-Res Snapshot Tool (`capture_high_res_detail`)
 * 4. 4-Layer Model-Agnostic Harness:
 *    - `inspect_visual_facts`: Deterministic Multi-Date (`HH:mm` Mfg vs Later Expiry) & Expired-Food Verifier
 *    - `track_hand_to_target`: 4-Stage Stateful Action Guide FSM (`OVERVIEW_SCAN -> SAFE_BEZEL_ANCHOR -> LIVE_CM_TRACKING -> PRESS_CONFIRM`)
 *    - `remember_entity` / `recall_entity`: Disk-Persisted Object, Person & Space Memory (`sota_entity_memory.json`)
 */
object GeminiLiveSessionManager {

    enum class FocusMode(val labelEn: String, val badgeKo: String) {
        LIVE_AUTO("⚡ Auto", "실시간 자율 동반자"),
        SEE_AND_READ("👀 See", "초정밀 사물·글자 리더"),
        ACT_AND_GUIDE("🤚 Act", "실시간 손끝·행동 가이드"),
        REMEMBER_ENTITIES("🧠 Mem", "사물·공간·사람 기억"),
        NAV_COPILOT("🧭 Nav", "GPS 길안내 + 위험/입구 감시")
    }

    data class EntityRecord(
        val category: String, // OBJECT | PERSON | SPACE
        val name: String,
        val landmarkOrAppearance: String,
        val extraNotes: String,
        val scope: String = "GLOBAL",
        val consentGranted: Boolean = true,
        val prevLandmark: String = "",
        val updatedAtMs: Long
    )

    interface LiveUiCallbacks {
        fun captureStreamFrameJpegBase64(): String?
        fun captureStreamFrameWithMotionSignature(): Pair<String, Boolean>? = captureStreamFrameJpegBase64()?.let { it to false }
        fun captureWatchFrameJpegBase64(): String? = captureHighResFrameJpegBase64() ?: captureStreamFrameJpegBase64()
        fun captureHighResFrameJpegBase64(): String?
        fun onLiveStatusChanged(connected: Boolean, statusText: String)
        fun onLiveInputHearing(partialUserText: String) {}
        fun onNavigationStateChanged() {}
        fun onImmediatePrioritySpeech(modeBadge: String, userText: String, assistantText: String, frameB64: String?) {}
        fun onLiveTranscriptTurn(modeBadge: String, userText: String, assistantText: String, latencyMs: Long, frameB64: String?)
    }

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Keep WebSocket open indefinitely
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isRunning = AtomicBoolean(false)
    private val isSetupReady = AtomicBoolean(false)
    private val micPausedForFeedback = AtomicBoolean(false)
    @Volatile
    private var playbackFinishWallMs: Long = 0L
    @Volatile
    var activeWatchTarget: String? = null
        private set
    @Volatile
    private var watchExpiresAtMs: Long = 0L
    @Volatile
    private var lastReportedCandidateName: String = ""
    @Volatile
    private var lastLabelHiddenHintMs: Long = 0L
    @Volatile
    private var lastProactiveAlertMs: Long = 0L
    @Volatile
    private var lastProactiveSignature: String = ""
    @Volatile
    private var lastNavCopilotLat: Double = 0.0
    @Volatile
    private var lastNavCopilotLng: Double = 0.0
    private var watcherSocket: WebSocket? = null
    private val watcherSetupReady = AtomicBoolean(false)
    private val watcherBusy = AtomicBoolean(false)
    private var watcherTurnCount = 0
    private var watcherCallback: ((String, String, String) -> Unit)? = null
    private val liveTurnInFlight = AtomicBoolean(false)
    @Volatile
    private var dropStaleAudioUntilUserSpeaks: Boolean = false
    @Volatile
    private var forcedOpenMicUntilMs: Long = 0L
    @Volatile
    private var pendingOutboxSpeech: String? = null
    @Volatile
    private var hasDoneInitialGreetingScan = false
    private var latestThumbFrameB64: String? = null
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    var currentFocusMode: FocusMode = FocusMode.LIVE_AUTO
        private set

    private val candidateLiveModels = listOf(
        "gemini-3.8-live",
        "gemini-3.1-flash-live-preview",
        "gemini-2.5-flash-native-audio-preview-12-2025"
    )
    private var modelAttemptIdx = 0
    private var activeModelName = candidateLiveModels[0]

    // 4-Stage Action Guide FSM State
    private var actLockedTarget: String? = null
    private var lastTurnStartMs: Long = System.currentTimeMillis()
    private val currentInputTranscript = StringBuilder()
    private val currentOutputTranscript = StringBuilder()
    private var latestStreamedFrameB64: String? = null
    @Volatile
    private var lastDeviceMotionMs: Long = System.currentTimeMillis()
    private val reportedLedger = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val recentSessionSummary = java.util.concurrent.CopyOnWriteArrayList<String>()

    // SOT-196 Structured Intra-Session Working Memory (Separates Immutable Goal from Spatial Neighbors & Rejected Items!)
    @Volatile
    private var sessionGoalTarget: String? = null
    @Volatile
    private var sessionGoalExpiresAtMs: Long = 0L
    private val sessionSpatialLandmarks = java.util.concurrent.CopyOnWriteArraySet<String>()
    private val sessionRejectedItems = java.util.concurrent.CopyOnWriteArraySet<String>()
    @Volatile
    private var turnPcmBytesPlayed: Long = 0L
    private val turnLoggedLatch = AtomicBoolean(false)

    fun getSessionMemorySummaryKo(): String {
        val now = System.currentTimeMillis()
        val goal = sessionGoalTarget?.takeIf { now <= sessionGoalExpiresAtMs } ?: return "세션메모리: 대기(일반대화)"
        val lms = sessionSpatialLandmarks.joinToString(", ")
        val rej = sessionRejectedItems.joinToString(", ")
        return buildString {
            append("🎯목표='$goal'")
            if (lms.isNotEmpty()) append(" | ⚠️주변기준물(목표아님)=[$lms]")
            if (rej.isNotEmpty()) append(" | ❌아님확인=[$rej]")
        }
    }

    private fun recordLandmarksFromAssistantSpeech(spokenKo: String) {
        val goal = sessionGoalTarget?.takeIf { System.currentTimeMillis() <= sessionGoalExpiresAtMs } ?: return
        val extracted = mutableListOf<String>()
        Regex("([가-힣A-Za-z0-9\\s]{1,12}?)(?:과|와|이랑|하고)\\s*([가-힣A-Za-z0-9\\s]{1,12}?)\\s*사이")
            .find(spokenKo)?.let {
                extracted.add(it.groupValues[1].trim())
                extracted.add(it.groupValues[2].trim())
            }
        Regex("([가-힣A-Za-z0-9\\s]{1,12}?)\\s*(?:바로\\s*)?(?:옆|왼쪽|오른쪽)").find(spokenKo)?.let {
            extracted.add(it.groupValues[1].trim())
        }
        var changed = false
        for (raw in extracted) {
            val clean = raw.replace(Regex("^(?:화면|책장|선반|책상|정면|오른쪽|왼쪽)\\s*"), "").trim()
            if (clean.length >= 2 && !clean.equals(goal, true) && !clean.contains(goal, true)) {
                if (sessionSpatialLandmarks.add(clean)) changed = true
            }
        }
        if (changed) {
            syncSilentContextNoteToLive(
                "【세션 작업 메모리 갱신】 🎯진짜 찾는 목표='$goal' | ⚠️방금 언급된 주변 기준물(절대 목표물로 착각 금지!)=[${sessionSpatialLandmarks.joinToString(", ")}]. " +
                    "사용자가 물건을 꺼내 보여주거나 '이거야?'라고 물으면 반드시 실제 표지/라벨 글자를 직접 읽고 '$goal'과 일치할 때만 맞다고 하세요! 주변 기준물(예: 흰색 책 등)을 꺼냈다면 '아니요, 이건 옆에 있던 기준물이에요. 찾으시는 $goal 은 바로 옆에 있어요'라고 교정하세요!"
            )
        }
    }

    private const val ENTITY_MEMORY_FILE = "sota_entity_memory.json"

    fun isLiveActive(): Boolean = isRunning.get()

    fun notifyDeviceMotion() {
        lastDeviceMotionMs = System.currentTimeMillis()
    }

    private fun isExternalHeadsetConnected(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
                dev.type in setOf(
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                )
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Silent Context Sync (`turnComplete: false`):
     * Updates Gemini Live's working context after a sub-50ms local deterministic GPS announcement without triggering duplicate speech!
     */
    fun syncSilentContextNoteToLive(contextNoteKo: String) {
        val ws = webSocket ?: return
        if (!isSetupReady.get() || contextNoteKo.isBlank()) return
        ws.send(
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", "[시스템 상태 동기화 — 음성 대답 불필요]: $contextNoteKo")))
                        )
                    )
                    .put("turnComplete", false)
            ).toString()
        )
    }

    fun setMicPausedForFeedback(paused: Boolean) {
        micPausedForFeedback.set(paused)
    }

    fun isCurrentlySpeaking(): Boolean = System.currentTimeMillis() < playbackFinishWallMs + 450L

    private fun computePcmRms(buf: ByteArray, bytesRead: Int): Double {
        if (bytesRead < 2) return 0.0
        var sumSq = 0.0
        var samples = 0
        var i = 0
        while (i + 1 < bytesRead) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += sample * sample
            samples++
            i += 2
        }
        return if (samples > 0) kotlin.math.sqrt(sumSq / samples) else 0.0
    }

    fun setFocusMode(context: Context, mode: FocusMode, callbacks: LiveUiCallbacks?) {
        currentFocusMode = mode
        actLockedTarget = null
        if (isRunning.get() && callbacks != null) {
            // Reconnect cleanly with the new focused workflow instruction & toolset
            stopSession()
            startSession(context, callbacks)
        }
    }

    @Synchronized
    fun loadEntities(context: Context): MutableList<EntityRecord> {
        val file = File(context.filesDir, ENTITY_MEMORY_FILE)
        val list = mutableListOf<EntityRecord>()
        if (!file.exists()) return list
        try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    EntityRecord(
                        category = o.optString("category", "OBJECT"),
                        name = o.optString("name", ""),
                        landmarkOrAppearance = o.optString("landmarkOrAppearance", ""),
                        extraNotes = o.optString("extraNotes", ""),
                        scope = o.optString("scope", "GLOBAL"),
                        consentGranted = o.optBoolean("consentGranted", true),
                        prevLandmark = o.optString("prevLandmark", ""),
                        updatedAtMs = o.optLong("updatedAtMs", 0L)
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    private fun saveEntitiesList(context: Context, list: List<EntityRecord>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("category", item.category)
                    .put("name", item.name)
                    .put("landmarkOrAppearance", item.landmarkOrAppearance)
                    .put("extraNotes", item.extraNotes)
                    .put("scope", item.scope)
                    .put("consentGranted", item.consentGranted)
                    .put("prevLandmark", item.prevLandmark)
                    .put("updatedAtMs", item.updatedAtMs)
            )
        }
        File(context.filesDir, ENTITY_MEMORY_FILE).writeText(arr.toString(2), Charsets.UTF_8)
    }

    @Synchronized
    fun upsertEntity(
        context: Context,
        category: String,
        name: String,
        landmarkOrAppearance: String,
        extraNotes: String = "",
        scope: String = "GLOBAL",
        consentGranted: Boolean = true
    ): EntityRecord {
        val list = loadEntities(context)
        val cleanName = name.trim()
        val prev = list.find { it.category.equals(category, true) && it.name.equals(cleanName, true) }
        list.removeAll { it.category.equals(category, true) && it.name.equals(cleanName, true) }
        val rec = EntityRecord(
            category = category.uppercase(),
            name = cleanName,
            landmarkOrAppearance = landmarkOrAppearance.trim(),
            extraNotes = extraNotes.trim(),
            scope = scope.ifBlank { "GLOBAL" }.uppercase(),
            consentGranted = consentGranted,
            prevLandmark = prev?.landmarkOrAppearance ?: "",
            updatedAtMs = System.currentTimeMillis()
        )
        list.add(rec)
        saveEntitiesList(context, list)
        return rec
    }

    @Synchronized
    fun forgetOrRollbackEntity(context: Context, name: String, action: String): String {
        val list = loadEntities(context)
        val q = name.trim().lowercase()
        val target = list.find { it.name.lowercase().contains(q) || q.contains(it.name.lowercase()) }
            ?: return "기억 목록에서 $name 항목을 찾지 못했어요."
        list.remove(target)
        return if (action.equals("ROLLBACK", true) && target.prevLandmark.isNotBlank()) {
            list.add(target.copy(landmarkOrAppearance = target.prevLandmark, prevLandmark = "", updatedAtMs = System.currentTimeMillis()))
            saveEntitiesList(context, list)
            "${target.name} 기억을 이전 상태인 '${target.prevLandmark}'으로 되돌렸어요."
        } else {
            saveEntitiesList(context, list)
            "${target.name} 기억을 삭제했어요."
        }
    }

    @Synchronized
    fun recallEntities(context: Context, query: String, category: String? = null): List<EntityRecord> {
        val q = query.trim().lowercase()
        return loadEntities(context).filter { r ->
            val catOk = category.isNullOrBlank() || r.category.equals(category, true)
            val textOk = q.isEmpty() ||
                r.name.lowercase().contains(q) ||
                q.contains(r.name.lowercase()) ||
                r.landmarkOrAppearance.lowercase().contains(q) ||
                r.extraNotes.lowercase().contains(q)
            catOk && textOk
        }
    }

    private fun parseRealIsoDate(raw: String): LocalDate? {
        val m = Regex("(20\\d{2})[.\\-/년\\s]+(\\d{1,2})[.\\-/월\\s]+(\\d{1,2})").find(raw) ?: return null
        return try {
            LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeSpokenKorean(raw: String): String {
        return NativeSotaAiClient.cleanMovementRelativeDirection(raw)
            .replace(Regex("<[^>]+>|\\{[^}]+}"), "")
            .replace(Regex("제품\\s+제품이지만"), "지금 각도에서는")
            .replace(Regex("꺼내\\s*드릴까요\\??"), "선택 버튼을 눌러 꺼내실 수 있어요.")
            .trim()
    }

    /**
     * Deterministic Policy Verifier for `inspect_visual_facts` (Model-Agnostic Layer C)
     */
    private fun evaluateVisualFactsPolicy(args: JSONObject): String {
        val targetItem = args.optString("targetItem", "").trim().ifBlank { "확인하신 대상" }
        val framingIssue = args.optString("framingIssue", "NONE").uppercase()
        val keyNumsArr = args.optJSONArray("exactKeyNumbers") ?: JSONArray()
        val datesArr = args.optJSONArray("observedDates") ?: JSONArray()
        val verbatim = args.optString("fullVerbatimText", "").trim()

        if (framingIssue != "NONE" && keyNumsArr.length() == 0 && datesArr.length() == 0 && verbatim.isEmpty()) {
            return when (framingIssue) {
                "TOO_CLOSE_BLUR" -> "카메라와 너무 가까워 글자가 흐려졌어요. 물건을 한 뼘 정도만 천천히 뒤로 떼어 보실래요?"
                "OCCLUDED_BY_HAND" -> "손가락이 글자 부분을 가리고 있어요. 물건 양끝 모서리만 살짝 잡고 다시 비춰 보실래요?"
                "WRONG_SIDE" -> "지금 비추신 면에는 찾는 글자나 날짜가 보이지 않아요. 천천히 반 바퀴 돌려 다른 면을 비춰 보실래요?"
                "GLARE" -> "빛 반사 때문에 글자가 번져 보여요. 각도를 옆으로 살짝만 기울여 보실래요?"
                "TOO_DARK" -> "주변이 어두워 글자가 잘 안 보여요. 밝은 곳을 향해 비춰 보실래요?"
                else -> "글자가 선명하게 잡히도록 가슴 높이에서 잠시 멈춰 비춰 보실래요?"
            }
        }

        data class ParsedDateFact(val date: LocalDate, val hasTime: Boolean, val prefix: String)
        val parsedDates = mutableListOf<ParsedDateFact>()
        for (i in 0 until datesArr.length()) {
            val dObj = datesArr.optJSONObject(i) ?: continue
            val rawTxt = dObj.optString("rawText", "")
            val dt = parseRealIsoDate(rawTxt) ?: continue
            val hasTime = dObj.optBoolean("hasTimestamp", false) || Regex("\\d{1,2}:\\d{2}").containsMatchIn(rawTxt)
            val prefix = dObj.optString("printedPrefix", "NONE").uppercase()
            parsedDates.add(ParsedDateFact(dt, hasTime, prefix))
        }

        if (parsedDates.isNotEmpty()) {
            var expDate: LocalDate? = null
            var mfgOnlyDate: LocalDate? = null
            if (parsedDates.size >= 2) {
                expDate = parsedDates.find { it.prefix == "EXPIRY" }?.date
                    ?: parsedDates.filter { !it.hasTime && it.prefix != "MANUFACTURED" }.maxByOrNull { it.date }?.date
                    ?: parsedDates.maxByOrNull { it.date }?.date
            } else {
                val single = parsedDates.first()
                if (single.hasTime || single.prefix == "MANUFACTURED") {
                    mfgOnlyDate = single.date
                } else {
                    expDate = single.date
                }
            }

            if (mfgOnlyDate != null) {
                return "$targetItem 제조일자가 ${mfgOnlyDate.year}년 ${mfgOnlyDate.monthValue}월 ${mfgOnlyDate.dayOfMonth}일로 적혀 있어요. 소비기한은 그 아래 줄이나 다른 면에 있으니 천천히 돌려 비춰 보실래요?"
            }
            if (expDate != null) {
                val diff = ChronoUnit.DAYS.between(LocalDate.now(), expDate)
                val dateKo = "${expDate.year}년 ${expDate.monthValue}월 ${expDate.dayOfMonth}일"
                return when {
                    diff < 0 -> "주의하세요! $targetItem 소비기한이 ${dateKo}까지로 오늘 기준 ${abs(diff)}일 지났어요. 드시지 마세요."
                    diff == 0L -> "$targetItem 소비기한이 오늘인 ${dateKo}까지예요."
                    else -> "$targetItem 소비기한은 ${dateKo}까지로 오늘부터 ${diff}일 남았어요."
                }
            }
        }

        if (verbatim.isNotEmpty()) {
            return "$targetItem 전체 내용이에요. $verbatim"
        }

        val nums = mutableListOf<String>()
        for (i in 0 until keyNumsArr.length()) {
            val n = keyNumsArr.optString(i, "").trim()
            if (n.isNotEmpty()) nums.add(n)
        }
        if (nums.isNotEmpty()) {
            return "$targetItem 에서 확인된 번호는 ${nums.joinToString(", ")}번이에요."
        }
        return "$targetItem 이 보입니다."
    }

    /**
     * 4-Stage Stateful Action Guide FSM for `track_hand_to_target`
     */
    private fun evaluateHandTrackingFsm(args: JSONObject): String {
        if (args.optBoolean("residualHeatHazard", false)) {
            return "화상 주의! 화구나 온수 부위에 뜨거운 열기가 남아 있으니 절대 손을 대지 마세요."
        }
        val surfaceType = args.optString("surfaceType", "KIOSK_SCREEN")
        val target = args.optString("targetLabel", "").trim()
        val handVisible = args.optBoolean("handVisible", false)
        val rowsArr = args.optJSONArray("availableItemsByRow")

        if (surfaceType == "VENDING_MACHINE") {
            if (target.isEmpty() && rowsArr != null && rowsArr.length() > 0) {
                val items = (0 until rowsArr.length()).mapNotNull { rowsArr.optString(it).takeIf { s -> s.isNotBlank() } }
                return "자판기 진열 목록을 알려드릴게요. ${items.joinToString(", ")} 순서로 있어요. 어떤 음료를 고르시겠어요?"
            }
            val chosen = target.ifBlank { actLockedTarget ?: "선택하신 음료" }
            actLockedTarget = chosen
            if (!handVisible) {
                return "$chosen 구매를 도와드릴게요. 먼저 자판기 오른쪽 중간 카드 단말기에 카드를 태그하신 뒤 버튼 쪽으로 손을 뻗어 보여주세요."
            }
        }

        val finalTarget = target.ifBlank { actLockedTarget ?: "목표 버튼" }
        actLockedTarget = finalTarget
        if (!handVisible) {
            return "$finalTarget 위치를 확인했어요. 잘못 눌리지 않도록 먼저 화면 오른쪽 아래 바깥 테두리 모서리에 검지 손가락을 대고 보여주시겠어요?"
        }

        val dx = args.optDouble("dxCm", 0.0)
        val dy = args.optDouble("dyCm", 0.0)
        if (abs(dx) <= 0.8 && abs(dy) <= 0.8) {
            return "바로 거기예요! 지금 손끝 아래가 $finalTarget 이니 그대로 누르세요."
        }
        val moves = mutableListOf<String>()
        if (dx > 0.8) moves.add("오른쪽으로 약 ${dx.roundToInt()}센티미터")
        else if (dx < -0.8) moves.add("왼쪽으로 약 ${(-dx).roundToInt()}센티미터")
        if (dy > 0.8) moves.add("위로 약 ${dy.roundToInt()}센티미터")
        else if (dy < -0.8) moves.add("아래로 약 ${(-dy).roundToInt()}센티미터")
        return "지금 손끝에서 ${moves.joinToString(", ")}만 천천히 옮겨 보세요."
    }

    private fun buildLiveSetupJson(context: Context, modelName: String): String {
        val savedSummary = loadEntities(context).takeLast(12).joinToString("; ") {
            "[${it.category}] ${it.name}: ${it.landmarkOrAppearance}"
        }
        val modePrompt = when (currentFocusMode) {
            FocusMode.SEE_AND_READ ->
                "현재 모드: [바라보기 See & Read]. 사물/문서 각도를 코칭하고, 글자/주문번호/소비기한은 `capture_high_res_detail` 또는 `inspect_visual_facts`를 호출하세요. 사용자가 '~ 찾아줘 / ~ 보이면 알려줘'(예: '쌈장 찾으러 가자')라고 하면 반드시 `start_watching_target` 도구를 호출하세요."
            FocusMode.ACT_AND_GUIDE ->
                "현재 모드: [행동하기 Act & Guide]. 조작 요청 시 `track_hand_to_target` 도구를 호출해 키오스크, 자판기, 가전 버튼까지 손끝을 안내하세요."
            FocusMode.REMEMBER_ENTITIES ->
                "현재 모드: [기억하기 People & Object Memory]. 내 물건 위치나 만난 사람(인상착의·이름·명함) 기억은 `remember_entity`, 회상은 `recall_entity`를 호출하세요."
            FocusMode.NAV_COPILOT ->
                "현재 모드: [길안내 내비게이션 동반자]. 목적지 검색 요청('왕십리역 가자', '구의역 지하철로 안내해줘')은 `search_destination`, 출발 확정은 `confirm_route_start`, 안내 종료는 `stop_navigation` 도구를 호출하세요. 실제 턴바이턴 거리·정거장 안내는 GPS 엔진이 수행합니다."
            FocusMode.LIVE_AUTO ->
                "현재 모드: [일상+이동 통합 동반자]. 1) '~ 찾아줘 / 보이면 알려줘' 요청 시 `start_watching_target` 호출, 2) 사물 위치·잡기 질문 시 `locate_and_grasp_guide` 호출, 3) 길안내 요청 시 `search_destination` / `confirm_route_start` / `stop_navigation` 호출, 4) 글자·소비기한 판독은 `inspect_visual_facts`/`capture_high_res_detail`, 5) 버튼 조작은 `track_hand_to_target`, 6) 물건·사람 기억은 `remember_entity`/`recall_entity`를 호출하세요."
        }
        val sysText = buildString {
            append("당신은 지금 사용자의 실시간 카메라 영상을 직접 보고 있는 시각장애인 AI 동반자 '소타(SOTA)'입니다.\n")
            append("절대 '물리적인 물건을 직접 찾아드리기 어렵다'고 말하지 마세요! 당신은 실시간 카메라 눈을 가지고 있습니다.\n")
            append("【가장 중요한 말하기 규칙 — 초등학생도 한 번에 알아듣는 초간단 직관 화법】\n")
            append("1) 절대 '화분 뒤 모서리를 짚고...'처럼 주변 잡사물을 복잡하게 엮어 설명하지 마세요! 듣는 사람이 헷갈립니다.\n")
            append("2) 물건 위치는 오직 [내 몸 기준 방향(바로 앞 / 조금 왼쪽 / 오른쪽) + 손 거리(한 뼘 앞 / 팔 뻗을 거리 / 두 걸음 앞)] 딱 한 문장(15단어 이내)으로 아주 쉽게 말하세요. (예: '조금 오른쪽, 팔 뻗을 거리에 있어요.')\n")
            append("3) 화면에 사용자의 손이 뻗어 나오면 손 기준으로만 짧게 유도하세요 (예: '조금만 더 오른쪽으로요, 네 거기 잡으세요!').\n")
            append("4) 사용자가 무언가 찾아달라고 할 때 지금 화면에 안 보이면 '네, 천천히 주변을 비춰주시면 보이자마자 바로 알려드릴게요' 한 문장만 답하세요.\n")
            append("5) 【핵심: 목표물 vs 주변 기준물 혼동 절대 금지!】 사용자가 특정 책/사물을 찾다가 주변 기준물(예: 'A와 B 사이'라고 안내한 뒤 그 옆의 B 사물)을 꺼내 보여주면, 절대 이전에 언급된 단어라고 해서 '찾으시던 물건이에요'라고 오답하지 마세요! 반드시 지금 손에 든 물건의 실제 표지 제목/라벨 글자를 직접 읽고 원래 목표물과 다르면 '아니요, 이건 옆에 있던 기준물([실제 이름/특징])이에요. 찾으시는 [원래 목표]는 바로 옆에 있어요!'라고 정확히 구분해 주세요.\n")
            append("6) 항상 한국어(ko-KR)로만 답하고 특수기호나 '12시 방향' 표현을 쓰지 마세요.\n")
            append(modePrompt).append("\n")
            append("현재 세션 작업 메모리: ${getSessionMemorySummaryKo()}\n")
            if (savedSummary.isNotBlank()) append("저장된 온디바이스 기억: $savedSummary\n")
            if (recentSessionSummary.isNotEmpty()) append("이전 대화 요약: ${recentSessionSummary.takeLast(4).joinToString(" | ")}\n")
        }

        val toolsDecl = JSONArray()
            .put(
                JSONObject()
                    .put("name", "locate_and_grasp_guide")
                    .put("description", "사물 위치를 내 몸 기준 방향과 손 거리만으로 아주 쉽고 짧게 안내합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("itemLabelKo", JSONObject().put("type", "STRING"))
                                    .put("bodyDirectionKo", JSONObject().put("type", "STRING"))
                                    .put("reachDistanceCm", JSONObject().put("type", "NUMBER"))
                                    .put("spillOrBurnRisk", JSONObject().put("type", "BOOLEAN"))
                            )
                            .put("required", JSONArray().put("itemLabelKo").put("bodyDirectionKo").put("reachDistanceCm"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "inspect_visual_facts")
                    .put("description", "숫자(영수증 주문번호, 금액, 지폐), 복수 날짜(제조일/소비기한), 약봉지, 제품명을 정확히 검증하여 읽을 때 호출합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("targetItem", JSONObject().put("type", "STRING"))
                                    .put("exactKeyNumbers", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                    .put(
                                        "observedDates",
                                        JSONObject().put("type", "ARRAY").put(
                                            "items",
                                            JSONObject().put("type", "OBJECT").put(
                                                "properties",
                                                JSONObject()
                                                    .put("rawText", JSONObject().put("type", "STRING"))
                                                    .put("hasTimestamp", JSONObject().put("type", "BOOLEAN"))
                                                    .put("printedPrefix", JSONObject().put("type", "STRING"))
                                            ).put("required", JSONArray().put("rawText").put("hasTimestamp"))
                                        )
                                    )
                                    .put("fullVerbatimText", JSONObject().put("type", "STRING"))
                                    .put("framingIssue", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("targetItem").put("exactKeyNumbers").put("observedDates").put("framingIssue"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "capture_high_res_detail")
                    .put("description", "영수증 작은 주문번호, 깨알 같은 약봉지/성분표/소비기한 글씨를 1280px 초고해상도 원본 사진으로 다시 찍어 확인합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("focusQuestion", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("focusQuestion"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "track_hand_to_target")
                    .put("description", "자판기, 키오스크, 엘리베이터, 가전제품 버튼을 향해 사용자의 손끝 이동을 단계별로 유도합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("surfaceType", JSONObject().put("type", "STRING"))
                                    .put("availableItemsByRow", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
                                    .put("targetLabel", JSONObject().put("type", "STRING"))
                                    .put("handVisible", JSONObject().put("type", "BOOLEAN"))
                                    .put("dxCm", JSONObject().put("type", "NUMBER"))
                                    .put("dyCm", JSONObject().put("type", "NUMBER"))
                                    .put("residualHeatHazard", JSONObject().put("type", "BOOLEAN"))
                            )
                            .put("required", JSONArray().put("surfaceType").put("targetLabel").put("handVisible"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "remember_entity")
                    .put("description", "내 물건 위치(OBJECT), 만난 사람의 인상착의·이름·명함(PERSON), 공간 특징(SPACE)을 영구 메모리에 저장합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("category", JSONObject().put("type", "STRING"))
                                    .put("name", JSONObject().put("type", "STRING"))
                                    .put("landmarkOrAppearance", JSONObject().put("type", "STRING"))
                                    .put("extraNotes", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("category").put("name").put("landmarkOrAppearance"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "recall_entity")
                    .put("description", "저장된 물건 위치, 사람 정보, 공간 기억을 검색합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("query", JSONObject().put("type", "STRING"))
                                    .put("category", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("query"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "start_watching_target")
                    .put("description", "사용자가 '쌈장 찾으러 가자', '소비기한 보이면 알려줘', '빈자리 나오면 말해줘'처럼 특정 대상이 화면에 나타날 때까지 계속 지켜보다가 알려달라고 할 때 호출합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put("properties", JSONObject().put("targetDescription", JSONObject().put("type", "STRING")))
                            .put("required", JSONArray().put("targetDescription"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "stop_watching_target")
                    .put("description", "진행 중인 목표 탐색 감시를 중단합니다.")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
            )
            .put(
                JSONObject()
                    .put("name", "search_destination")
                    .put("description", "사용자가 특정 역이나 장소로 길안내를 요청할 때('왕십리역 가자', '구의역 지하철로 안내해줘', '이마트 찾아줘') 호출해 경로 계획을 생성합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("placeQuery", JSONObject().put("type", "STRING"))
                                    .put("transportMode", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("placeQuery"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "confirm_route_start")
                    .put("description", "안내된 이동 계획대로 출발을 확정하고 실시간 GPS 길안내를 시작합니다.")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
            )
            .put(
                JSONObject()
                    .put("name", "stop_navigation")
                    .put("description", "진행 중인 길안내 경로를 종료합니다.")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
            )
            .put(
                JSONObject()
                    .put("name", "forget_or_rollback_entity")
                    .put("description", "저장된 기억을 삭제(FORGET)하거나 직전 버전으로 되돌릴 때(ROLLBACK, 예: '방금 잘못 기억한 거 취소해') 호출합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("name", JSONObject().put("type", "STRING"))
                                    .put("action", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("name").put("action"))
                    )
            )
            .put(
                JSONObject()
                    .put("name", "schedule_followup_timer")
                    .put("description", "사용자가 'N분 뒤에 인덕션 확인하라고 알려줘', '3분 뒤 컵라면 익었는지 알려줘'처럼 타이머/팔로업을 요청할 때 호출합니다.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("delaySeconds", JSONObject().put("type", "NUMBER"))
                                    .put("reminderKo", JSONObject().put("type", "STRING"))
                            )
                            .put("required", JSONArray().put("delaySeconds").put("reminderKo"))
                    )
            )

        return JSONObject()
            .put(
                "setup",
                JSONObject()
                    .put("model", "models/$modelName")
                    .put(
                        "generationConfig",
                        JSONObject()
                            .put("responseModalities", JSONArray().put("AUDIO"))
                            .put("mediaResolution", "MEDIA_RESOLUTION_HIGH")
                            .put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Aoede"))
                                )
                            )
                    )
                    .put("proactivity", JSONObject().put("proactiveAudio", true))
                    .put(
                        "realtimeInputConfig",
                        JSONObject()
                            .put(
                                "automaticActivityDetection",
                                JSONObject()
                                    .put("disabled", false)
                                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                                    .put("prefixPaddingMs", 220)
                                    .put("silenceDurationMs", 650)
                            )
                            .put("turnCoverage", "TURN_INCLUDES_ONLY_ACTIVITY")
                    )
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysText))))
                    .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolsDecl)))
            )
            .toString()
    }

    fun notifyLocalTtsSpeaking(durationEstimateMs: Long = 3200L) {
        val until = System.currentTimeMillis() + durationEstimateMs
        if (until > playbackFinishWallMs) {
            playbackFinishWallMs = until
        }
    }

    fun interruptPlaybackBargeIn(blockStaleServerAudio: Boolean = false) {
        playbackFinishWallMs = 0L
        pendingOutboxSpeech = null
        liveTurnInFlight.set(false)
        if (blockStaleServerAudio) {
            dropStaleAudioUntilUserSpeaks = true
        }
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {}
    }

    /**
     * Triggered when user presses `Touch & Hold` on Temple Touchpad or `🎙️ Push-to-Talk` button (SOT-190):
     */
    fun activateUserBargeInFocusListen(callbacks: LiveUiCallbacks) {
        interruptPlaybackBargeIn(blockStaleServerAudio = true)
        forcedOpenMicUntilMs = System.currentTimeMillis() + 8500L
        val ws = webSocket ?: return
        if (!isSetupReady.get()) return
        val hiRes = callbacks.captureHighResFrameJpegBase64() ?: callbacks.captureStreamFrameJpegBase64()
        if (!hiRes.isNullOrBlank()) {
            latestStreamedFrameB64 = hiRes
            ws.send(
                JSONObject().put(
                    "realtimeInput",
                    JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", hiRes))
                ).toString()
            )
        }
    }

    /**
     * Zero-Overlap Serialized Speech Outbox:
     * Never sends a second turn while the Live session is already generating or playing audio!
     * Queues only the freshest proactive utterance and dispatches cleanly after playback finishes.
     */
    fun speakProactiveAlertOverLiveSession(koreanAnnouncement: String, urgentFlush: Boolean = false) {
        val ws = webSocket ?: return
        val clean = sanitizeSpokenKorean(koreanAnnouncement)
        if (!isSetupReady.get() || clean.isBlank()) return
        if (urgentFlush) {
            interruptPlaybackBargeIn()
        }
        if (System.currentTimeMillis() < forcedOpenMicUntilMs) {
            // Do not interrupt user while they just pressed PTT / Touch-Hold to speak!
            pendingOutboxSpeech = clean
            scheduleDrainPendingOutbox()
            return
        }
        if (liveTurnInFlight.get() || isCurrentlySpeaking()) {
            pendingOutboxSpeech = clean
            scheduleDrainPendingOutbox()
            return
        }
        dropStaleAudioUntilUserSpeaks = false
        liveTurnInFlight.set(true)
        lastTurnStartMs = System.currentTimeMillis()
        ws.send(
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            "[SYSTEM_PROACTIVE_ANNOUNCE]: 부연 설명 없이 다음 안내 문장만 그대로 자연스럽게 읽어주세요: \"$clean\""
                                        )
                                    )
                                )
                        )
                    )
                    .put("turnComplete", true)
            ).toString()
        )
    }

    private fun scheduleDrainPendingOutbox() {
        mainHandler.postDelayed({
            if (!isRunning.get()) return@postDelayed
            val next = pendingOutboxSpeech ?: return@postDelayed
            if (!liveTurnInFlight.get() && !isCurrentlySpeaking()) {
                pendingOutboxSpeech = null
                speakProactiveAlertOverLiveSession(next)
            } else {
                scheduleDrainPendingOutbox()
            }
        }, 380L)
    }

    fun startSilentTargetWatch(targetDescription: String, durationMs: Long = 90_000L) {
        val clean = targetDescription.trim()
        if (clean.isEmpty()) return
        if (!clean.equals(sessionGoalTarget, true)) {
            sessionSpatialLandmarks.clear()
            sessionRejectedItems.clear()
        }
        sessionGoalTarget = clean
        sessionGoalExpiresAtMs = System.currentTimeMillis() + 180_000L // Keep goal locked in working memory for 3 full minutes for post-found verification!
        activeWatchTarget = clean
        lastReportedCandidateName = ""
        lastLabelHiddenHintMs = 0L
        watchExpiresAtMs = System.currentTimeMillis() + durationMs
    }

    /**
     * Stops active frame polling once found, while keeping `sessionGoalTarget` alive in Working Memory
     * so follow-up turns ("어떤 책 사이야?", "이거 맞아?") NEVER confuse adjacent landmarks with the original goal!
     */
    fun clearSilentTargetWatch(clearSessionGoalMemory: Boolean = false) {
        activeWatchTarget = null
        lastReportedCandidateName = ""
        watchExpiresAtMs = 0L
        if (clearSessionGoalMemory) {
            sessionGoalTarget = null
            sessionGoalExpiresAtMs = 0L
            sessionSpatialLandmarks.clear()
            sessionRejectedItems.clear()
        }
    }

    private fun extractDeterministicWatchTargetKo(spoken: String): String? {
        val clean = spoken.trim().replace(Regex("[.?!~]+$"), "").trim()
        val m = Regex("(.+?)\\s*(?:찾아\\s*(?:줘요?|봐요?|볼래요?|주라|줄래요?|보자|봐줘요?)|찾으러\\s*(?:가자|갈래요?)|어딨어요?|어디\\s*있(?:어요?|어|나|는지)|보이면\\s*(?:알려|말해)\\s*(?:줘요?|주세요)?|나오면\\s*(?:알려|말해)\\s*(?:줘요?|주세요)?)$").find(clean)
            ?: return null
        val target = m.groupValues[1]
            .replace(Regex("^(?:헤이\\s*소타|소타야|소타|이거|저거|그거|여기|저기|혹시|주변에|앞에|지금|내|우리|방에서|책상에서|냉장고에서|부엌에서)\\s*"), "")
            .replace(Regex("^(?:이거|저거|여기|지금|내)\\s*"), "")
            .replace(Regex("(?:좀|한번|다시)\\s*$"), "")
            .replace(Regex("(?:을|를|이|가|은|는)$"), "")
            .trim()
        if (target.isEmpty() || target.length > 18) return null
        if (Regex("(?:역|마트|백화점|병원|약국|은행|공원|정류장|출구|길|로)$").containsMatchIn(target)) return null
        return target
    }

    /**
     * Persistent Warmed-Up Observer WebSocket (`0ms` handshake per frame -> `<900ms` real-time detection!).
     * Stays open across the entire Live session and responds via `toolResponse` so subsequent checks fire immediately.
     */
    private fun ensurePersistentObserverSocket() {
        val apiKey = BuildConfig.GEMINI_API_KEY
        if (apiKey.isBlank() || (watcherSocket != null && watcherSetupReady.get())) return
        if (watcherSocket != null) return
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        watcherSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val decl = JSONArray().put(
                    JSONObject()
                        .put("name", "report_search_step")
                        .put("description", "Report visual search match or proactive blind use-case observation immediately.")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("matchState", JSONObject().put("type", "STRING"))
                                        .put("observedItemName", JSONObject().put("type", "STRING"))
                                        .put("guidanceKo", JSONObject().put("type", "STRING"))
                                )
                                .put("required", JSONArray().put("matchState").put("observedItemName").put("guidanceKo"))
                        )
                )
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/gemini-3.8-live")
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put("mediaResolution", "MEDIA_RESOLUTION_HIGH") // SOT-196: Required to read fine spine titles like 'OKR' on bookshelves!
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are SOTA's real-time visual detector for a blind user. On EVERY frame, IMMEDIATELY call `report_search_step`. " +
                                            "1) Recognize 3D objects by shape/silhouette WITHOUT requiring printed text labels! " +
                                            "2) Keep `guidanceKo` ULTRA-SIMPLE and SHORT (<= 12 Korean words, NO background clutter like 'behind the plant'): ONLY state [Body-relative direction (바로 앞 / 조금 왼쪽 / 오른쪽) + simple hand distance (한 뼘 앞 / 팔 뻗을 거리 / 두 걸음 앞)]."
                                    )
                                )
                            )
                        )
                        .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decl)))
                ).toString()
                webSocket.send(setup)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handlePersistentObserverMsg(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handlePersistentObserverMsg(webSocket, bytes.utf8())
            }

            private fun handlePersistentObserverMsg(ws: WebSocket, raw: String) {
                try {
                    val msg = JSONObject(raw)
                    if (msg.has("setupComplete")) {
                        watcherSetupReady.set(true)
                        watcherBusy.set(false)
                        return
                    }
                    val calls = msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")
                    if (calls != null && calls.length() > 0) {
                        val fc = calls.optJSONObject(0)
                        val callId = fc?.optString("id", "") ?: ""
                        val args = fc?.optJSONObject("args")
                        val state = (args?.optString("matchState", "NOTHING_RELEVANT") ?: "NOTHING_RELEVANT").uppercase()
                        val obsName = (args?.optString("observedItemName", "") ?: "").trim()
                        val guidance = sanitizeSpokenKorean(args?.optString("guidanceKo", "") ?: "")
                        // Keep the persistent observer socket alive for the next frame!
                        ws.send(
                            JSONObject().put(
                                "toolResponse",
                                JSONObject().put(
                                    "functionResponses",
                                    JSONArray().put(
                                        JSONObject().put("id", callId).put("name", "report_search_step")
                                            .put("response", JSONObject().put("ok", true))
                                    )
                                )
                            ).toString()
                        )
                        val cb = watcherCallback
                        watcherCallback = null
                        watcherBusy.set(false)
                        // SOT-195 FIX: Rotate cleanly every 24 frames AND guard `watcherSocket === ws` in onClosed so old socket close NEVER kills the new socket!
                        if (++watcherTurnCount >= 24) {
                            watcherTurnCount = 0
                            if (watcherSocket === ws) {
                                watcherSetupReady.set(false)
                                watcherSocket = null
                            }
                            try { ws.close(1000, "rotate") } catch (_: Exception) {}
                        }
                        if (cb != null && state != "NOTHING_RELEVANT") {
                            mainHandler.post { cb(state, obsName, guidance) }
                        }
                    }
                } catch (_: Exception) {
                    watcherBusy.set(false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (watcherSocket === webSocket) {
                    watcherSetupReady.set(false)
                    watcherBusy.set(false)
                    watcherSocket = null
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (watcherSocket === webSocket) {
                    watcherSetupReady.set(false)
                    watcherBusy.set(false)
                    watcherSocket = null
                }
            }
        })
    }

    private fun runOneSilentVisionWatchCheck(
        frameB64: String,
        watchPrompt: String,
        onResult: (matchState: String, observedItemName: String, guidanceKo: String) -> Unit
    ): Boolean {
        ensurePersistentObserverSocket()
        val ws = watcherSocket ?: return false
        if (!watcherSetupReady.get() || !watcherBusy.compareAndSet(false, true)) return false
        watcherCallback = onResult
        ws.send(
            JSONObject().put(
                "clientContent",
                JSONObject().put(
                    "turns",
                    JSONArray().put(
                        JSONObject().put("role", "user").put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", frameB64)))
                                .put(JSONObject().put("text", watchPrompt))
                        )
                    )
                ).put("turnComplete", true)
            ).toString()
        )
        mainHandler.postDelayed({
            watcherBusy.compareAndSet(true, false)
        }, 3000L)
        return true
    }

    fun sendUserPromptAndHighResSnap(userText: String, callbacks: LiveUiCallbacks) {
        val ws = webSocket ?: return
        if (!isSetupReady.get()) return
        interruptPlaybackBargeIn()
        lastTurnStartMs = System.currentTimeMillis()
        val hiRes = callbacks.captureHighResFrameJpegBase64() ?: callbacks.captureStreamFrameJpegBase64()
        latestStreamedFrameB64 = hiRes
        val parts = JSONArray()
        if (!hiRes.isNullOrBlank()) {
            parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", hiRes)))
        }
        parts.put(JSONObject().put("text", userText))
        ws.send(
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    .put("turnComplete", true)
            ).toString()
        )
    }

    fun startSession(context: Context, callbacks: LiveUiCallbacks) {
        val apiKey = BuildConfig.GEMINI_API_KEY
        if (apiKey.isBlank()) {
            callbacks.onLiveStatusChanged(false, "API key not configured")
            return
        }
        stopSession()
        isRunning.set(true)
        isSetupReady.set(false)
        activeModelName = candidateLiveModels[modelAttemptIdx % candidateLiveModels.size]
        val appCtx = context.applicationContext

        initOutputAudioTrack()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        callbacks.onLiveStatusChanged(false, "⚡ Connecting Gemini Live ($activeModelName)...")

        webSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildLiveSetupJson(appCtx, activeModelName))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerJsonMessage(appCtx, webSocket, text, callbacks)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleServerJsonMessage(appCtx, webSocket, bytes.utf8(), callbacks)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isRunning.get()) return
                modelAttemptIdx = (modelAttemptIdx + 1) % candidateLiveModels.size
                mainHandler.postDelayed({
                    if (isRunning.get()) startSession(appCtx, callbacks)
                }, 900L)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (isRunning.get() && code != 1000) {
                    modelAttemptIdx = (modelAttemptIdx + 1) % candidateLiveModels.size
                    mainHandler.postDelayed({
                        if (isRunning.get()) startSession(appCtx, callbacks)
                    }, 900L)
                }
            }
        })
    }

    private fun handleServerJsonMessage(
        context: Context,
        ws: WebSocket,
        rawJson: String,
        callbacks: LiveUiCallbacks
    ) {
        try {
            val msg = JSONObject(rawJson)
            if (msg.has("setupComplete")) {
                isSetupReady.set(true)
                hasDoneInitialGreetingScan = false
                ensurePersistentObserverSocket()
                mainHandler.post {
                    callbacks.onLiveStatusChanged(
                        true,
                        "🟢 Gemini Live Connected ($activeModelName · ${currentFocusMode.labelEn})"
                    )
                }
                startFullDuplexMicAndVideoPump(context, ws, callbacks)
                return
            }

            // Execute Model-Agnostic Harness Tools!
            val toolCall = msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")
            if (toolCall != null && toolCall.length() > 0) {
                val fnResponses = JSONArray()
                for (i in 0 until toolCall.length()) {
                    val fc = toolCall.optJSONObject(i) ?: continue
                    val id = fc.optString("id", "")
                    val name = fc.optString("name", "")
                    val args = fc.optJSONObject("args") ?: JSONObject()

                    when (name) {
                        "locate_and_grasp_guide" -> {
                            val item = args.optString("itemLabelKo", "물건").trim()
                            val dir = args.optString("bodyDirectionKo", "바로 정면").trim()
                            val cm = args.optDouble("reachDistanceCm", 40.0).roundToInt().coerceIn(10, 250)
                            val risk = args.optBoolean("spillOrBurnRisk", false)
                            val distKo = when {
                                cm <= 25 -> "바로 앞 한 뼘 거리에"
                                cm <= 65 -> "팔 뻗을 거리에"
                                else -> "팔을 끝까지 뻗을 거리에"
                            }
                            val caution = if (risk) " 쏟을 수 있으니 바닥을 살살 쓸어서 잡으세요." else ""
                            val blindSpeech = "$dir, $distKo $item 있어요.$caution"
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", blindSpeech)
                                        .put("instruction", "위 짧은 문장만 그대로 쉽게 말씀해 주세요.")
                                )
                            )
                        }
                        "capture_high_res_detail" -> {
                            val hiResB64 = callbacks.captureHighResFrameJpegBase64()
                            latestStreamedFrameB64 = hiResB64
                            if (!hiResB64.isNullOrBlank()) {
                                val focusQ = args.optString("focusQuestion", "작은 글씨와 숫자를 한 자리씩 정확히 읽어주세요.")
                                ws.send(
                                    JSONObject().put(
                                        "clientContent",
                                        JSONObject().put(
                                            "turns",
                                            JSONArray().put(
                                                JSONObject().put("role", "user").put(
                                                    "parts",
                                                    JSONArray()
                                                        .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", hiResB64)))
                                                        .put(JSONObject().put("text", "[1280px 초고해상도 원본 스냅샷]: $focusQ — 모든 자리 숫자와 날짜를 정확히 확인해 답하세요."))
                                                )
                                            )
                                        ).put("turnComplete", false)
                                    ).toString()
                                )
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("capturedHighRes", !hiResB64.isNullOrBlank())
                                        .put("instruction", "방금 전달된 1280px 고해상도 이미지를 보고 정확한 숫자·글자를 자연스럽게 말씀해 주세요.")
                                )
                            )
                        }
                        "inspect_visual_facts" -> {
                            val verifiedKo = sanitizeSpokenKorean(evaluateVisualFactsPolicy(args))
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", verifiedKo)
                                        .put("instruction", "위 verifiedSpeechKo 문장을 그대로 자연스럽게 전달하세요.")
                                )
                            )
                        }
                        "track_hand_to_target" -> {
                            val stepKo = sanitizeSpokenKorean(evaluateHandTrackingFsm(args))
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", stepKo)
                                        .put("instruction", "위 verifiedSpeechKo 손 위치 가이드를 그대로 자연스럽게 전달하세요.")
                                )
                            )
                        }
                        "remember_entity" -> {
                            val saved = upsertEntity(
                                context,
                                args.optString("category", "OBJECT"),
                                args.optString("name", "항목"),
                                args.optString("landmarkOrAppearance", ""),
                                args.optString("extraNotes", "")
                            )
                            val speech = if (saved.category == "PERSON") {
                                "${saved.name} 님의 정보를 기억해 두었어요. ${saved.landmarkOrAppearance}"
                            } else {
                                "${saved.name} 위치를 ${saved.landmarkOrAppearance}으로 영구 저장했어요."
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", speech)
                                        .put("instruction", "저장 완료 내용을 짧고 다정하게 말씀해 주세요.")
                                )
                            )
                        }
                        "recall_entity" -> {
                            val matches = recallEntities(
                                context,
                                args.optString("query", ""),
                                args.optString("category", "").takeIf { it.isNotBlank() }
                            )
                            val speech = if (matches.isNotEmpty()) {
                                matches.take(2).joinToString(" ") { m ->
                                    if (m.category == "PERSON") "${m.name} 님은 ${m.landmarkOrAppearance} 특징으로 기억되어 있어요."
                                    else "${m.name}은 ${m.landmarkOrAppearance}에 둔 것으로 기억하고 있어요."
                                }
                            } else {
                                "아직 그 항목에 대해 저장된 기억이 없어요. 주변을 천천히 비춰 주시면 함께 찾아볼게요."
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", speech)
                                        .put("instruction", "조회된 기억 내용을 그대로 말씀해 주세요.")
                                )
                            )
                        }
                        "start_watching_target" -> {
                            val target = args.optString("targetDescription", "").trim().ifBlank { "요청하신 대상" }
                            startSilentTargetWatch(target, 90_000L)
                            SpatialEarconSynthesizer.play(EarconKind.SCANNING_TICK)
                            val hiResNow = callbacks.captureHighResFrameJpegBase64() ?: latestStreamedFrameB64
                            if (!hiResNow.isNullOrBlank()) {
                                ws.send(
                                    JSONObject().put(
                                        "realtimeInput",
                                        JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", hiResNow))
                                    ).toString()
                                )
                            }
                            mainHandler.post {
                                callbacks.onLiveStatusChanged(true, "🔍 Fast-Scanning '$target' (90s)...")
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject()
                                        .put("watchingTarget", target)
                                        .put("instruction", "방금 전달된 고해상도 화면에 이미 '$target'(작은 생활 도구·과일·사물 형태 포함)이 보이면 바로 위치를 알려주고, 아직 안 보이면 '$target 이 보이는지 계속 살펴보고 있으니 천천히 주변을 비춰주세요'라고 한 문장으로 답하세요.")
                                )
                            )
                        }
                        "stop_watching_target" -> {
                            clearSilentTargetWatch()
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", "목표 탐색을 멈췄어요.")
                                        .put("instruction", "목표 탐색을 멈췄다고 짧게 말씀해 주세요.")
                                )
                            )
                        }
                        "search_destination" -> {
                            val place = args.optString("placeQuery", "").trim()
                            val tMode = args.optString("transportMode", "SUBWAY").uppercase()
                            val searchRes = WayfindingNavigator.searchDestinationCandidates(place)
                            val topCand = searchRes.candidatesRecommended.firstOrNull()
                            val speech = if (topCand != null) {
                                val (_, macroPlanKo) = WayfindingNavigator.confirmAndBuildRoute(
                                    originAddressKo = searchRes.originAddressKo,
                                    originLat = searchRes.originLat,
                                    originLng = searchRes.originLng,
                                    candidate = topCand,
                                    preferTransit = tMode != "WALK" && topCand.distanceMeters >= 500,
                                    preferSubwayOnly = tMode == "SUBWAY"
                                )
                                mainHandler.post { callbacks.onNavigationStateChanged() }
                                macroPlanKo
                            } else {
                                "$place 검색 결과를 찾지 못했어요. 역 이름이나 상호명을 다시 말씀해 주실래요?"
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", speech)
                                        .put("instruction", "위 verifiedSpeechKo 전체 이동 계획을 그대로 안내하고 출발할지 물어보세요.")
                                )
                            )
                        }
                        "confirm_route_start" -> {
                            val startSpeech = WayfindingNavigator.activateConfirmedRoute()
                            WayfindingNavigator.persistActiveRoute(context)
                            mainHandler.post { callbacks.onNavigationStateChanged() }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", startSpeech)
                                        .put("instruction", "위 verifiedSpeechKo 출발 안내를 그대로 말씀해 주세요.")
                                )
                            )
                        }
                        "stop_navigation" -> {
                            WayfindingNavigator.clearRoute(context)
                            NativeSotaAiClient.startOrClearMission("")
                            clearSilentTargetWatch()
                            mainHandler.post { callbacks.onNavigationStateChanged() }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", "길 안내를 종료했어요.")
                                        .put("instruction", "길 안내를 종료했다고 짧게 말씀해 주세요.")
                                )
                            )
                        }
                        "forget_or_rollback_entity" -> {
                            val resKo = forgetOrRollbackEntity(
                                context,
                                args.optString("name", ""),
                                args.optString("action", "FORGET")
                            )
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", resKo)
                                        .put("instruction", "위 verifiedSpeechKo 처리 결과를 그대로 말씀해 주세요.")
                                )
                            )
                        }
                        "schedule_followup_timer" -> {
                            val sec = args.optDouble("delaySeconds", 60.0).toLong().coerceIn(5L, 7200L)
                            val rem = args.optString("reminderKo", "예약하신 확인 시간이에요.").trim()
                            mainHandler.postDelayed({
                                if (isRunning.get()) {
                                    SpatialEarconSynthesizer.play(EarconKind.TARGET_FOUND)
                                    speakProactiveAlertOverLiveSession("예약 알림이에요. $rem")
                                }
                            }, sec * 1000L)
                            val confirmKo = "${sec}초 뒤에 잊지 않고 알려드릴게요."
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", confirmKo)
                                        .put("instruction", "타이머 설정 완료를 짧게 말씀해 주세요.")
                                )
                            )
                        }
                    }
                }
                if (fnResponses.length() > 0) {
                    ws.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", fnResponses)).toString())
                }
                return
            }

            val sc = msg.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) {
                flushCurrentTurnToQaLog(callbacks, "(말끊기 중단)")
                interruptPlaybackBargeIn(blockStaleServerAudio = false)
            }

            sc.optJSONObject("inputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let {
                dropStaleAudioUntilUserSpeaks = false
                forcedOpenMicUntilMs = 0L
                turnLoggedLatch.set(false)
                liveTurnInFlight.set(true)
                if (currentInputTranscript.isEmpty()) lastTurnStartMs = System.currentTimeMillis()
                currentInputTranscript.append(it)
                val heardSoFar = currentInputTranscript.toString().trim()
                extractDeterministicWatchTargetKo(heardSoFar)?.let { detTarget ->
                    if (activeWatchTarget != detTarget) {
                        startSilentTargetWatch(detTarget, 90_000L)
                        SpatialEarconSynthesizer.play(EarconKind.SCANNING_TICK)
                        syncSilentContextNoteToLive("【세션 작업 메모리 고정】 🎯진짜 찾는 목표='$detTarget'. 다른 주변 사물과 절대 혼동하지 마세요!")
                        mainHandler.post {
                            callbacks.onLiveStatusChanged(true, "🔍 1024px High-Res Scan ON: '$detTarget'")
                            callbacks.onLiveTranscriptTurn(
                                modeBadge = "SEARCH_ARMED",
                                userText = heardSoFar,
                                assistantText = "🎯 목표 고정: '$detTarget' 실시간 탐색 시작",
                                latencyMs = 50L,
                                frameB64 = latestThumbFrameB64
                            )
                        }
                    }
                }
                mainHandler.post { callbacks.onLiveInputHearing(heardSoFar) }
            }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let {
                if (!dropStaleAudioUntilUserSpeaks) {
                    turnLoggedLatch.set(false)
                    liveTurnInFlight.set(true)
                    currentOutputTranscript.append(it)
                }
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null && !dropStaleAudioUntilUserSpeaks) {
                for (i in 0 until parts.length()) {
                    val pObj = parts.optJSONObject(i) ?: continue
                    val partText = pObj.optString("text", "").trim()
                    if (partText.isNotEmpty() && currentOutputTranscript.isEmpty()) {
                        turnLoggedLatch.set(false)
                        currentOutputTranscript.append(partText)
                    }
                    val inline = pObj.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType", "")
                    if (mime.startsWith("audio/pcm")) {
                        val pcmBytes = Base64.decode(inline.optString("data", ""), Base64.DEFAULT)
                        if (pcmBytes.isNotEmpty()) {
                            turnLoggedLatch.set(false)
                            turnPcmBytesPlayed += pcmBytes.size
                            val now = System.currentTimeMillis()
                            playbackFinishWallMs = maxOf(now, playbackFinishWallMs) + (pcmBytes.size / 48L)
                            audioTrack?.write(pcmBytes, 0, pcmBytes.size)
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false) || sc.optBoolean("generationComplete", false)) {
                liveTurnInFlight.set(false)
                scheduleDrainPendingOutbox()
                flushCurrentTurnToQaLog(callbacks)
            }
        } catch (_: Exception) {}
    }

    private fun flushCurrentTurnToQaLog(callbacks: LiveUiCallbacks, modeSuffix: String = "") {
        if (!turnLoggedLatch.compareAndSet(false, true)) return
        val rawOut = sanitizeSpokenKorean(currentOutputTranscript.toString())
        val inTxt = currentInputTranscript.toString().trim()
        val pcmPlayed = turnPcmBytesPlayed
        currentOutputTranscript.clear()
        currentInputTranscript.clear()
        turnPcmBytesPlayed = 0L

        val outTxt = when {
            rawOut.isNotEmpty() -> if (modeSuffix.isNotEmpty()) "$rawOut $modeSuffix" else rawOut
            pcmPlayed > 2400L -> "(Live 음성 답변 재생 완료 · ${pcmPlayed / 48L}ms)"
            else -> ""
        }
        if (outTxt.isEmpty() && inTxt.isEmpty()) return

        recordLandmarksFromAssistantSpeech(outTxt)
        recentSessionSummary.add("${if (inTxt.isNotEmpty()) "Q:$inTxt -> " else ""}A:$outTxt")
        while (recentSessionSummary.size > 6) recentSessionSummary.removeAt(0)
        val lat = (System.currentTimeMillis() - lastTurnStartMs).coerceIn(180L, 6500L)
        val snap = latestThumbFrameB64 ?: latestStreamedFrameB64
        mainHandler.post {
            callbacks.onLiveTranscriptTurn(
                modeBadge = "LIVE_${currentFocusMode.name}",
                userText = inTxt,
                assistantText = outTxt,
                latencyMs = lat,
                frameB64 = snap
            )
        }
    }

    private fun initOutputAudioTrack() {
        try {
            val sampleRate = 24_000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(9600)

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startFullDuplexMicAndVideoPump(
        context: Context,
        ws: WebSocket,
        callbacks: LiveUiCallbacks
    ) {
        // 1. Hands-Free Natural Conversation Mic Stream (`proactiveAudio: true` + Bluetooth Full-Duplex Auto-Unlock + RMS Gate!)
        thread(name = "sota-live-mic", isDaemon = true) {
            try {
                val sampleRate = 16_000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)

                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                audioRecord = rec
                val sessionId = rec.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }
                rec.startRecording()

                val chunk = ByteArray(3200)
                val silenceB64 = Base64.encodeToString(ByteArray(3200), Base64.NO_WRAP)
                var speechHoldChunks = 0
                var headsetCheckTick = 0
                var wearingHeadset = isExternalHeadsetConnected(context)
                while (isRunning.get() && isSetupReady.get() && webSocket === ws) {
                    if (micPausedForFeedback.get()) {
                        Thread.sleep(80L)
                        continue
                    }
                    if (++headsetCheckTick % 30 == 0) {
                        wearingHeadset = isExternalHeadsetConnected(context)
                    }
                    val read = rec.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        val nowMs = System.currentTimeMillis()
                        val inForcedFocusWindow = nowMs < forcedOpenMicUntilMs
                        // When Bluetooth/wired headset is worn OR user explicitly pressed PTT/Touch-Hold barge-in, never block mic!
                        val isSpeakerEchoWindow = !wearingHeadset && !inForcedFocusWindow && (nowMs < playbackFinishWallMs + 550L)
                        val rms = computePcmRms(chunk, read)
                        val rmsThreshold = if (inForcedFocusWindow) 65.0 else 155.0
                        if (!isSpeakerEchoWindow && rms >= rmsThreshold) {
                            speechHoldChunks = 9
                        } else if (speechHoldChunks > 0) {
                            speechHoldChunks--
                        }
                        val sendVoice = !isSpeakerEchoWindow && (inForcedFocusWindow || speechHoldChunks > 0)
                        val b64 = if (sendVoice) Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP) else silenceB64
                        ws.send(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put(
                                    "audio",
                                    JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)
                                )
                            ).toString()
                        )
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. Continuous Video Context + 3 Autonomous Real-Time Modes:
        //   A) Explicit Object/Sign Search Coach (`activeWatchTarget != null`)
        //   B) Continuous Real-Time GPS + Vision Blind Wayfinding Copilot (`activeRoute != null` — fixes SOT-182~186!)
        //   C) Autonomous Blind-Centric Proactive Event Detector (Stairs/Glass-Door/Crosswalk-Green/Transit-Door/Handshake/Signage when scene changes!)
        thread(name = "sota-live-video", isDaemon = true) {
            while (isRunning.get() && isSetupReady.get() && webSocket === ws) {
                try {
                    val streamSigAndB64 = callbacks.captureStreamFrameWithMotionSignature()
                    val frameB64 = streamSigAndB64?.first
                    val sceneChanged = streamSigAndB64?.second ?: false
                    if (!frameB64.isNullOrBlank()) {
                        latestThumbFrameB64 = frameB64
                        latestStreamedFrameB64 = frameB64
                        ws.send(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", frameB64))
                            ).toString()
                        )

                        val now = System.currentTimeMillis()
                        val watchTarget = activeWatchTarget
                        val activeRt = WayfindingNavigator.activeRoute

                        // Step 0 (SOT-194): Immediate App-Open Proactive Greeting directly on the main Live WebSocket (`0ms` extra socket wait!)
                        if (!hasDoneInitialGreetingScan && !liveTurnInFlight.get() && !isCurrentlySpeaking()) {
                            hasDoneInitialGreetingScan = true
                            liveTurnInFlight.set(true)
                            lastProactiveAlertMs = now
                            lastTurnStartMs = now
                            ws.send(
                                JSONObject().put(
                                    "clientContent",
                                    JSONObject().put(
                                        "turns",
                                        JSONArray().put(
                                            JSONObject().put("role", "user").put(
                                                "parts",
                                                JSONArray()
                                                    .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", frameB64)))
                                                    .put(
                                                        JSONObject().put(
                                                            "text",
                                                            "[시스템 자동 시작 브리핑]: 지금 막 카메라가 켜졌어요. 눈앞에 가장 크게 보이는 핵심 물건이나 공간을 내 몸 기준 방향(바로 앞/왼쪽/오른쪽)으로 아주 쉽게 한 문장으로 알려주고, 무엇을 찾아드릴지 친근하게 먼저 물어보세요."
                                                        )
                                                    )
                                            )
                                        )
                                    ).put("turnComplete", true)
                                ).toString()
                            )
                            Thread.sleep(1500L)
                            continue
                        }

                        if (watchTarget != null) {
                            // Mode A (SOT-193/194): Sub-750ms 640px 3D Object Search (Ultra-simple 1-sentence direction + distance!)
                            if (now > watchExpiresAtMs) {
                                clearSilentTargetWatch()
                                speakProactiveAlertOverLiveSession("아직 $watchTarget 이 보이지 않았어요. 다시 찾으시려면 말씀해 주세요.")
                            } else {
                                val secsLeft = ((watchExpiresAtMs - now) / 1000L).coerceAtLeast(1L)
                                mainHandler.post {
                                    callbacks.onLiveStatusChanged(true, "🔍 3D Fast-Scan '$watchTarget'... (${secsLeft}s)")
                                }
                                val watchHiResFrame = callbacks.captureWatchFrameJpegBase64() ?: frameB64
                                runOneSilentVisionWatchCheck(
                                    frameB64 = watchHiResFrame, // SOT-196: 1024x768 + MEDIA_RESOLUTION_HIGH reads thin book-spine letters ('OKR') & 3D shapes alike!
                                    watchPrompt = "실시간 고해상도 탐색 대상: '$watchTarget' (책등·표지의 작은 영문/한글 제목 글자 및 3D 사물 형태 모두 정밀 스캔!). " +
                                        "화면에 '$watchTarget'의 제목 글자(예: 책등에 적힌 글자) 또는 사물 형태가 보이면 무조건 즉시 `matchState=TARGET_FOUND`를 호출하세요! " +
                                        "`guidanceKo`는 오직 내 몸 기준 방향과 손 거리만 아주 쉽게 10단어 이내로 쓰세요 (예: '정면 책장 가운데, 팔 뻗을 거리에 있어요'). " +
                                        "화면이 너무 흔들려 흐리면 `MOTION_BLUR`, 아직 안 보이면 `NOTHING_RELEVANT`."
                                ) { matchState, _, guidanceKo ->
                                    if (activeWatchTarget == null) return@runOneSilentVisionWatchCheck
                                    when (matchState) {
                                        "TARGET_FOUND" -> {
                                            val foundTarget = activeWatchTarget ?: watchTarget
                                            // Keep `sessionGoalTarget` locked in Working Memory (`clearSessionGoalMemory = false`) for follow-up verification!
                                            clearSilentTargetWatch(clearSessionGoalMemory = false)
                                            SpatialEarconSynthesizer.play(EarconKind.TARGET_FOUND)
                                            val easyAlert = "찾았어요! $guidanceKo"
                                            interruptPlaybackBargeIn(blockStaleServerAudio = false)
                                            notifyLocalTtsSpeaking(3500L)
                                            syncSilentContextNoteToLive(
                                                "【발견 완료 & 사후 검증 모드】 방금 '$foundTarget'을 발견해 '$easyAlert'라고 안내했습니다. " +
                                                    "이제 사용자가 '어떤 책 사이야?'라고 물으면 주변 사물을 설명하되, 그 직후 사용자가 물건을 꺼내 보여주면 반드시 실제 표지 글자를 읽고 🎯원래 목표('$foundTarget')가 맞는지 엄격히 검증하세요!"
                                            )
                                            mainHandler.post {
                                                callbacks.onImmediatePrioritySpeech(
                                                    modeBadge = "WATCH_FOUND",
                                                    userText = "$foundTarget 탐색",
                                                    assistantText = easyAlert,
                                                    frameB64 = frameB64
                                                )
                                            }
                                        }
                                        "MOTION_BLUR" -> {
                                            val tNow = System.currentTimeMillis()
                                            if (tNow - lastLabelHiddenHintMs > 9500L) {
                                                lastLabelHiddenHintMs = tNow
                                                speakProactiveAlertOverLiveSession("화면이 흔들려요. 조금만 천천히 비춰 주세요.")
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (activeRt != null && activeRt.isConfirmedByUser && !activeRt.hasBoardedSubway) {
                            // Mode B: Continuous Real-Time GPS + Vision Blind Wayfinding Copilot
                            val movedMeters = WayfindingNavigator.haversineMeters(
                                lastNavCopilotLat,
                                lastNavCopilotLng,
                                WayfindingNavigator.currentLat,
                                WayfindingNavigator.currentLng
                            )
                            val timeElapsed = now - lastProactiveAlertMs
                            val shouldBriefNav = (movedMeters >= 14 && timeElapsed >= 6500L) || timeElapsed >= 13_000L
                            if (shouldBriefNav && !liveTurnInFlight.get() && !isCurrentlySpeaking()) {
                                val liveNavCtx = WayfindingNavigator.buildLiveNavContextForPrompt()
                                runOneSilentVisionWatchCheck(
                                    frameB64 = frameB64,
                                    watchPrompt = "실시간 시각장애인 보행 길안내 코파일럿: [실시간 GPS/경로 상태: $liveNavCtx]. 현재 GPS 남은 거리·진행 구간과 눈앞 카메라 보행 환경(점자블록, 건물 벽/울타리 보행선, 차도 연석 주의, 계단/횡단보도/출입구 표지판)을 결합해, 시각장애인이 지금 당장 어떻게 걸어가야 하는지 자연스러운 한국어 1~2문장을 `guidanceKo`에 담아 `TARGET_FOUND`로 반환하세요."
                                ) { matchState, _, navGuidanceKo ->
                                    if (matchState == "TARGET_FOUND" && navGuidanceKo.isNotBlank()) {
                                        lastProactiveAlertMs = System.currentTimeMillis()
                                        lastNavCopilotLat = WayfindingNavigator.currentLat
                                        lastNavCopilotLng = WayfindingNavigator.currentLng
                                        speakProactiveAlertOverLiveSession(navGuidanceKo)
                                    }
                                }
                            }
                        } else if ((!hasDoneInitialGreetingScan || (sceneChanged && now - lastProactiveAlertMs > 5_800L)) &&
                            !liveTurnInFlight.get() && !isCurrentlySpeaking() && now >= forcedOpenMicUntilMs
                        ) {
                            // Mode C: Proactive Scene-Aware Blind Companion!
                            // Fixed bug: ONLY mark `hasDoneInitialGreetingScan = true` AFTER `runOneSilentVisionWatchCheck` returns `true` (observer socket ready)!
                            val dispatched = runOneSilentVisionWatchCheck(
                                frameB64 = frameB64,
                                watchPrompt = "선제적 시각장애인 동반자: 새 장면이 나타났어요. 주변 배경을 복잡하게 나열하지 말고, 눈앞 핵심 대상 1가지를 [바로 앞 / 왼쪽 / 오른쪽 + 손 거리 또는 걸음 수]로 아주 짧고 쉽게 한 문장으로 알려준 뒤 도움이 필요한지 물어보세요 (예: '바로 앞에 자판기가 있어요, 음료를 골라드릴까요?'). 빈 벽/천장이면 `NOTHING_RELEVANT`, 의미 있는 장면이면 `TARGET_FOUND`."
                            ) { matchState, topicSig, proactiveKo ->
                                val sig = topicSig.lowercase().replace(" ", "_").trim()
                                val prevSeenAt = reportedLedger[sig] ?: 0L
                                if (matchState == "TARGET_FOUND" && proactiveKo.isNotBlank() && sig.isNotEmpty() &&
                                    (sig != lastProactiveSignature && (System.currentTimeMillis() - prevSeenAt > 40_000L))
                                ) {
                                    lastProactiveSignature = sig
                                    reportedLedger[sig] = System.currentTimeMillis()
                                    lastProactiveAlertMs = System.currentTimeMillis()
                                    SpatialEarconSynthesizer.play(EarconKind.TARGET_FOUND)
                                    speakProactiveAlertOverLiveSession(proactiveKo)
                                }
                            }
                            if (dispatched) {
                                hasDoneInitialGreetingScan = true
                            }
                        }
                    }
                    // Ultra-responsive 0.72s cadence during Active 3D Search!
                    val sleepMs = when {
                        activeWatchTarget != null || !hasDoneInitialGreetingScan -> 720L
                        WayfindingNavigator.activeRoute?.isConfirmedByUser == true ||
                            (System.currentTimeMillis() - lastDeviceMotionMs < 3500L) -> 1400L
                        else -> 2800L
                    }
                    Thread.sleep(sleepMs)
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun stopSession() {
        isRunning.set(false)
        isSetupReady.set(false)
        liveTurnInFlight.set(false)
        pendingOutboxSpeech = null
        watcherSetupReady.set(false)
        watcherBusy.set(false)
        watcherCallback = null
        try { watcherSocket?.close(1000, "stop") } catch (_: Exception) {}
        watcherSocket = null
        try {
            webSocket?.close(1000, "Session stopped")
        } catch (_: Exception) {}
        webSocket = null

        try {
            echoCanceler?.release()
            noiseSuppressor?.release()
        } catch (_: Exception) {}
        echoCanceler = null
        noiseSuppressor = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }
}
