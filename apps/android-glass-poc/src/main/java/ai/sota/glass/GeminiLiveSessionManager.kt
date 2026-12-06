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
        fun onUserBargeInStopSpeech() {}
        fun onImmediatePrioritySpeech(
            modeBadge: String,
            userText: String,
            assistantText: String,
            frameB64: String?,
            earcon: EarconKind = EarconKind.TARGET_FOUND
        ) {}
        fun onLiveTranscriptTurn(
            modeBadge: String,
            userText: String,
            assistantText: String,
            latencyMs: Long,
            frameB64: String?,
            speakAloud: Boolean = true
        )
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
    private val navInFlight = AtomicBoolean(false)
    @Volatile
    private var currentTurnId: Long = 1L
    @Volatile
    private var handledNavTurnId: Long = -1L
    @Volatile
    private var suppressedModelTurnId: Long = -1L
    @Volatile
    private var isInternalVerbatimReadoutTurn: Boolean = false
    @Volatile
    private var lastInputChunkWallMs: Long = 0L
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
    private var lastHazardAlertMs: Long = 0L
    @Volatile
    private var lastHazardTextKo: String = ""
    @Volatile
    private var lastHazardLat: Double = 0.0
    @Volatile
    private var lastHazardLng: Double = 0.0
    @Volatile
    private var lastNavGuidanceKo: String = ""
    @Volatile
    private var lastNavCopilotCheckMs: Long = 0L
    @Volatile
    private var lastNavCheckLat: Double = 0.0
    @Volatile
    private var lastNavCheckLng: Double = 0.0
    @Volatile
    private var lastNavCopilotLat: Double = 0.0
    @Volatile
    private var lastNavCopilotLng: Double = 0.0
    @Volatile
    private var highResSnapSeq: Int = 0
    @Volatile
    private var navResolveInFlightQuery: String = ""
    @Volatile
    private var navDebounceSeq: Int = 0
    private var watcherSocket: WebSocket? = null
    private val watcherSetupReady = AtomicBoolean(false)
    private val watcherBusy = AtomicBoolean(false)
    private var watcherTurnCount = 0
    private var watcherCallback: ((String, String, String) -> Unit)? = null
    private var narratorSocket: WebSocket? = null
    private val narratorSetupReady = AtomicBoolean(false)
    private val narratorInFlight = AtomicBoolean(false)
    private var narratorPendingSpeech: String? = null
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
    private sealed interface AudioActorCmd {
        data class EnqueuePcm(val epoch: Long, val fromNarrator: Boolean, val bytes: ByteArray) : AudioActorCmd
        data class FlushNow(val epoch: Long) : AudioActorCmd
        data object Shutdown : AudioActorCmd
    }

    private val audioActorQueue = java.util.concurrent.LinkedBlockingQueue<AudioActorCmd>()
    @Volatile
    private var audioPlaybackEpoch: Long = 1L
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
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
    @Volatile
    private var lastTurnStartMs: Long = System.currentTimeMillis()
    @Volatile
    private var firstTurnOutputMs: Long = 0L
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

    fun setLocalSpeakerActive(active: Boolean, maxDurationMs: Long = 6500L) {
        playbackFinishWallMs = if (active) {
            System.currentTimeMillis() + maxDurationMs.coerceIn(1800L, 12_000L)
        } else {
            System.currentTimeMillis() + 450L
        }
    }

    fun isCurrentlySpeaking(): Boolean = System.currentTimeMillis() < playbackFinishWallMs

    private fun isSemanticallySimilarGuidanceKo(prev: String, next: String, threshold: Double = 0.55): Boolean {
        val a = prev.trim()
        val b = next.trim()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val tokA = a.replace(Regex("[^가-힣0-9A-Za-z\\s]"), " ").split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
        val tokB = b.replace(Regex("[^가-힣0-9A-Za-z\\s]"), " ").split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
        if (tokA.size < 2 || tokB.size < 2) return a == b
        val shared = tokA.intersect(tokB).size.toDouble()
        return (shared / minOf(tokA.size, tokB.size).toDouble()) >= threshold
    }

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
            .replace(Regex("<[^>]+>|\\{[^}]+\\}"), "")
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
                "현재 모드: [길안내 내비게이션 동반자]. 사용자가 직접 목적지 이동을 말했을 때만 `search_destination`, 출발 확정은 `confirm_route_start`, 안내 종료는 `stop_navigation` 도구를 호출하세요."
            FocusMode.LIVE_AUTO ->
                "현재 모드: [일상+이동 통합 동반자]. 1) '~ 찾아줘 / 보이면 알려줘' 요청 시 `start_watching_target` 호출, 2) 사물 위치·잡기 질문 시 `locate_and_grasp_guide` 호출, 3) 길안내 요청 시 `search_destination` / `confirm_route_start` / `stop_navigation` 호출, 4) 글자·소비기한 판독은 `inspect_visual_facts`/`capture_high_res_detail`, 5) 버튼 조작은 `track_hand_to_target`, 6) 물건·사람 기억은 `remember_entity`/`recall_entity`를 호출하세요."
        }
        val sysText = buildString {
            append("당신은 전맹 및 저시력 시각장애인의 흰지팡이·안내견을 보완하는 차분하고 정직한 한국어 AI 동반자 '소타(SOTA)'입니다. 사용자는 앞이 전혀 보이지 않는다고 가정하고 안내하세요.\n")
            append("0) 【한국어 100% 고정】 주변 소음이나 음성 인식 오류로 스페인어·중국어·영어 단어가 들리더라도 사용자가 번역을 요청하지 않는 한 절대 외국어로 전환하지 말고 무조건 한국어로만 답하세요.\n")
            append("0-B) 【환각·추측 절대 금지(모르면 반드시 모른다고 답할 것!)】 유통기한/소비기한 날짜, 책 저자/옮긴이 이름, 약 이름, 가격, 숫자 중 단 한 글자라도 작거나 흐려서 100% 확실히 읽히지 않으면 절대 기억이나 추측으로 이름·날짜를 지어내지 마세요! 특히 시각(예: 10:04)을 날짜(3월 4일/4월 4일)로 착각하지 마세요. 확실치 않으면 `capture_high_res_detail`을 호출하거나 '지금 거리에서는 글씨가 작아 정확히 안 보여요. 한 뼘만 더 가까이 비춰 주실래요?'라고 솔직히 답하세요. 사용자가 '거기 써 있는데 왜 몰라?'라고 되물어도 절대 지어내지 말고 끝까지 정직하게 안 보인다고 말하세요.\n")
            append("【시각장애인 고유수용감각 & 촉각 중심 안내 원칙 — 색상/라벨 의존 절대 금지!】\n")
            append("1) 금지 표현: '사진 속', '이미지에', '화면에 보이는', '~로 보입니다', '식별 가능한 글자는 없습니다', 그리고 안 보이는 색상이나 옆 물건 글자만으로 위치를 말하는 표현('녹색 뚜껑 통이에요', '고추장 통 밑에 있어요', '흰색 테이블 위')을 절대 쓰지 마세요!\n")
            append("2) 유사 용기 구분 및 촉각 파지 코칭: 반찬통·장류통·약병처럼 모양이 비슷한 물건이 여러 개 있으면 반드시 먼저 각 통의 라벨 글자를 대조해 진짜 목표물이 어느 위치의 통인지 정확히 판별하세요(지금 손이 닿은 통이 목표물이 아니면 '지금 손이 닿은 앞쪽 통은 OO이에요'라고 먼저 알려줄 것!). 위치는 색상 없이 반드시 [① 화면에 손이 보이면 그 손 기준 앞/뒤/좌/우 위치, 손이 안 보이면 내 몸 정중앙/어깨선 방향 + 한 뼘/팔 뻗을 거리 + 선반/테이블 앞턱 기준 순서, ② 포개진 통이면 위에서 몇 번째(또는 아래쪽) 층인지, ③ 위에 얹힌 통·물건을 먼저 옆으로 들어 올리고 아래 통 양옆을 잡거나(열린 컵은 바닥을 손등으로 쓸어 잡기) 구체적으로 어떻게 꺼내야 하는지] 2문장 이내로 안내하세요.\n")
            append("3) 손에 든 사물·문서(약봉지·식품·책): 선명히 읽히는 [정확한 품명 + 소비기한/아침저녁약/금액]만 말하고, 글자가 뒷면이면 '글자가 반대편에 있으니 손에서 반 바퀴 돌려 비춰주세요'라고 안내하세요.\n")
            append("4) 보행·계단·문·신호등: [앞쪽 평탄 걸음 수 + 벽면/난간/점자블록 기준선 + 내리막 계단 첫 단/당기는 문 손잡이 위치/초록불 잔여 초]만 간결히 안내하며, 절대 차도 쪽 회피를 지시하지 마세요.\n")
            append("5) 목표물 vs 주변 기준물 분리: 찾던 물건 옆 다른 물건을 집어 보여주면 실제 글자를 읽고 '아니요, 이건 앞쪽(옆쪽)에 있던 OO이에요. 찾으시는 목표물은 방금 집으신 자리 바로 뒤(옆)에 있어요'라고 손 이동 방향을 교정하세요.\n")
            append("6) 불필요한 배경 설명 없이 항상 차분한 존댓말(~해요, ~있어요) 1~2문장 이내로 간결히 답하세요.\n")
            append(modePrompt).append("\n")
            append("현재 세션 작업 메모리: ${getSessionMemorySummaryKo()}\n")
            if (savedSummary.isNotBlank()) append("저장된 온디바이스 기억: $savedSummary\n")
            if (recentSessionSummary.isNotEmpty()) append("이전 대화 요약: ${recentSessionSummary.takeLast(4).joinToString(" | ")}\n")
        }

        val toolsDecl = JSONArray()
            .put(
                JSONObject()
                    .put("name", "locate_and_grasp_guide")
                    .put("description", "전맹 사용자를 위해 색상 대신 내 손/몸 기준 방향, 촉각 순서(앞뒤 몇 번째·위아래 층수), 그리고 안전하게 집어 꺼내는 방법을 안내합니다.")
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
                                    .put("handVisible", JSONObject().put("type", "BOOLEAN"))
                                    .put("handRelativeGuideKo", JSONObject().put("type", "STRING"))
                                    .put("tactileOrderKo", JSONObject().put("type", "STRING"))
                                    .put("stackedUnderOtherItem", JSONObject().put("type", "BOOLEAN"))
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
                    .put("description", "오직 사용자가 직접 음성으로 특정 장소 길안내를 요청했을 때만 호출합니다. 자동 시작 브리핑이나 사용자 발화가 없을 때는 절대 호출하지 마세요.")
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
                                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Kore"))
                                )
                            )
                    )
                    .put(
                        "realtimeInputConfig",
                        JSONObject()
                            .put(
                                "automaticActivityDetection",
                                JSONObject()
                                    .put("disabled", false)
                                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                                    .put("prefixPaddingMs", 300)
                                    .put("silenceDurationMs", 780)
                            )
                            .put("turnCoverage", "TURN_INCLUDES_ALL_INPUT")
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

    private fun enqueueAudioPcmNonBlocking(pcmBytes: ByteArray, fromNarrator: Boolean) {
        if (pcmBytes.isEmpty() || !isRunning.get()) return
        // SOT-211 Mutual Exclusion: While Fast-Scan (`activeWatchTarget != null`) or Priority Narrator (`narratorInFlight`) owns speech, drop competing Auto PCM!
        if (!fromNarrator && (narratorInFlight.get() || activeWatchTarget != null)) return
        audioActorQueue.offer(AudioActorCmd.EnqueuePcm(audioPlaybackEpoch, fromNarrator, pcmBytes))
    }

    fun interruptPlaybackBargeIn(blockStaleServerAudio: Boolean = false) {
        val nextEpoch = ++audioPlaybackEpoch
        playbackFinishWallMs = 0L
        pendingOutboxSpeech = null
        narratorPendingSpeech = null
        narratorInFlight.set(false)
        liveTurnInFlight.set(false)
        if (blockStaleServerAudio) {
            dropStaleAudioUntilUserSpeaks = true
        }
        audioActorQueue.clear()
        audioActorQueue.offer(AudioActorCmd.FlushNow(nextEpoch))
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
    /**
     * Isolated Persistent "Kore" Narrator WebSocket (`SOT-208`):
     * Synthesizes all deterministic harness utterances (Route Proposal, GPS Milestones, Hazard Alerts, Watch Found)
     * in the EXACT SAME calm female "Kore" 24kHz voice into `audioTrack` WITHOUT polluting the main conversational `webSocket`!
     */
    private fun ensureKoreNarratorSocket() {
        val apiKey = BuildConfig.GEMINI_API_KEY
        if (apiKey.isBlank() || (narratorSocket != null && narratorSetupReady.get())) return
        if (narratorSocket != null) return
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()
        val model = candidateLiveModels[modelAttemptIdx % candidateLiveModels.size]

        narratorSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/$model")
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put(
                                    "speechConfig",
                                    JSONObject().put(
                                        "voiceConfig",
                                        JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Kore"))
                                    )
                                )
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put("text", "사용자가 보낸 한국어 안내 문장을 앞뒤 덧붙임 없이 그대로 차분하고 또렷하게 낭독하세요.")
                                )
                            )
                        )
                ).toString()
                webSocket.send(setup)
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handleNarratorMsg(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handleNarratorMsg(webSocket, bytes.utf8())

            private fun handleNarratorMsg(ws: WebSocket, raw: String) {
                if (narratorSocket !== ws) return
                try {
                    val msg = JSONObject(raw)
                    if (msg.has("setupComplete")) {
                        narratorSetupReady.set(true)
                        narratorInFlight.set(false)
                        narratorPendingSpeech?.let { queued ->
                            narratorPendingSpeech = null
                            speakProactiveAlertOverLiveSession(queued, urgentFlush = false)
                        }
                        return
                    }
                    val sc = msg.optJSONObject("serverContent") ?: return
                    val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
                    if (parts != null && !dropStaleAudioUntilUserSpeaks) {
                        for (i in 0 until parts.length()) {
                            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                            if (inline.optString("mimeType", "").startsWith("audio/pcm")) {
                                val pcmBytes = Base64.decode(inline.optString("data", ""), Base64.DEFAULT)
                                if (pcmBytes.isNotEmpty()) {
                                    enqueueAudioPcmNonBlocking(pcmBytes, fromNarrator = true)
                                }
                            }
                        }
                    }
                    if (sc.optBoolean("turnComplete", false)) {
                        narratorInFlight.set(false)
                        scheduleDrainPendingOutbox()
                    }
                } catch (_: Exception) {
                    narratorInFlight.set(false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (narratorSocket === webSocket) {
                    narratorSetupReady.set(false)
                    narratorInFlight.set(false)
                    narratorSocket = null
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (narratorSocket === webSocket) {
                    narratorSetupReady.set(false)
                    narratorInFlight.set(false)
                    narratorSocket = null
                }
            }
        })
    }

    fun speakProactiveAlertOverLiveSession(koreanAnnouncement: String, urgentFlush: Boolean = false) {
        val clean = sanitizeSpokenKorean(koreanAnnouncement)
        if (!isRunning.get() || clean.isBlank()) return
        ensureKoreNarratorSocket()
        val nws = narratorSocket
        if (nws == null || !narratorSetupReady.get()) {
            narratorPendingSpeech = clean
            return
        }
        if (urgentFlush) {
            interruptPlaybackBargeIn(blockStaleServerAudio = false)
        } else if (System.currentTimeMillis() < forcedOpenMicUntilMs || liveTurnInFlight.get() || narratorInFlight.get() || isCurrentlySpeaking()) {
            pendingOutboxSpeech = clean
            scheduleDrainPendingOutbox()
            return
        }
        dropStaleAudioUntilUserSpeaks = false
        narratorInFlight.set(true)
        nws.send(
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", clean)))))
                    .put("turnComplete", true)
            ).toString()
        )
    }

    private fun scheduleDrainPendingOutbox() {
        mainHandler.postDelayed({
            if (!isRunning.get()) return@postDelayed
            val next = pendingOutboxSpeech ?: return@postDelayed
            if (!liveTurnInFlight.get() && !narratorInFlight.get() && !isCurrentlySpeaking()) {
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

    private fun stripKoreanWatchTargetParticle(raw: String, hasIntransitiveCue: Boolean): String {
        val s = raw.trim()
        if (s.length < 2) return s
        val last = s.last()
        val prevCode = s[s.length - 2].code
        val prevIsHangul = prevCode in 0xAC00..0xD7A3
        val prevHasBatchim = prevIsHangul && ((prevCode - 0xAC00) % 28 != 0)
        if (last == '을' && prevHasBatchim) return s.dropLast(1)
        if (last == '를' && prevIsHangul && !prevHasBatchim) return s.dropLast(1)
        if (hasIntransitiveCue) {
            if (last == '가' && s.length >= 3 && prevIsHangul && !prevHasBatchim) return s.dropLast(1)
            if (last == '이' && prevHasBatchim && !Regex("(?:잡이|걸이|깎이|받이|팡이|놀이|먹이)$").containsMatchIn(s)) {
                return s.dropLast(1)
            }
        }
        return s
    }

    private fun extractDeterministicWatchTargetKo(spoken: String): String? {
        val clean = spoken.trim().replace(Regex("[.?!~]+$"), "").trim()
        val m = Regex("(.+?)\\s*(찾아\\s*(?:줘요?|봐요?|볼래요?|주라|줄래요?|보자|봐줘요?)|찾으러\\s*(?:가자|갈래요?)|어딨어요?|어디\\s*있(?:어요?|어|나|는지)|(?:찾으면|발견하면|보이면|나오면)\\s*(?:알려|말해)\\s*(?:줘요?|주세요|줄래요?)?)$").find(clean)
            ?: return null
        val hasIntransitiveCue = Regex("보이면|나오면").containsMatchIn(m.groupValues[2])
        val rawTarget = m.groupValues[1]
            .replace(Regex("^(?:헤이\\s*소타|소타야|소타|아\\s*잠깐만|잠깐만|나|내가|우리|이거|저거|그거|여기|저기|쪽|혹시|주변에|앞에|지금|내|방에서|책상에서|냉장고에서|부엌에서)\\s*"), "")
            .replace(Regex("^(?:나|내가|우리|이거|저거|여기|지금|내)\\s*"), "")
            .replace(Regex("(?:좀|한번|다시)\\s*$"), "")
            .trim()
        val target = stripKoreanWatchTargetParticle(rawTarget, hasIntransitiveCue).trim()
        if (target.isEmpty() || target.length > 18) return null
        if (Regex("(?:역|마트|백화점|병원|약국|은행|공원|정류장|출구|길|로)$").containsMatchIn(target)) return null
        return target
    }

    private data class DeterministicNavCmd(
        val kind: String, // STOP_NAV | CONFIRM_START | SWITCH_MODE | PROPOSE_PLACE_NAV
        val placeQuery: String = "",
        val transportMode: String = "SUBWAY"
    )

    private fun extractDeterministicNavCommandKo(spoken: String): DeterministicNavCmd? {
        val clauses = spoken.split(Regex("[.?!~\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }
        val clean = clauses.lastOrNull().orEmpty()
        if (clean.isEmpty()) return null
        if (Regex("(?:길\\s*안내|내비게이션|경로\\s*안내)\\s*(?:종료|그만|중단|취소|꺼\\s*줘)|안내\\s*(?:종료|중단|그만\\s*해)").containsMatchIn(clean)) {
            return DeterministicNavCmd("STOP_NAV")
        }
        val activeRt = WayfindingNavigator.activeRoute
        val pendingUnconfirmed = activeRt != null && !activeRt.isConfirmedByUser
        if (pendingUnconfirmed &&
            Regex("^(?:(?:응|네|예|좋아요?|그래요?|오케이)\\s*)?(?:출발|시작|안내\\s*시작|가자|출발하자|시작하자)?(?:\\s*(?:하자|해\\s*줘요?|할래요?|할게요))?$").containsMatchIn(clean)
        ) {
            return DeterministicNavCmd("CONFIRM_START")
        }
        if (activeRt != null && Regex("(?:도보|걸어서|지하철|전철|버스)(?:으로|로)?\\s*(?:바꿔|변경|갈래|안내해)").containsMatchIn(clean)) {
            val mode = when {
                Regex("도보|걸어서").containsMatchIn(clean) -> "WALK"
                clean.contains("버스") -> "BUS"
                else -> "SUBWAY"
            }
            return DeterministicNavCmd("SWITCH_MODE", activeRt.destination.name, mode)
        }
        if (Regex("찾으러\\s*(?:가자|갈래)|먹어도|마셔도|소비기한|유통기한|읽어").containsMatchIn(clean) || clean.contains("?")) {
            return null
        }
        val m = Regex("^(.+?)\\s*(?:으로|로)?\\s*(?:길\\s*안내\\s*(?:해\\s*줘요?|해\\s*주세요|시작해?)?|안내\\s*해\\s*(?:줘요?|주세요)|길\\s*찾기\\s*(?:해\\s*줘요?|시작해?)?|가는\\s*길\\s*(?:알려\\s*줘요?|안내\\s*해\\s*줘요?)|가자|갈래요?|가고\\s*싶어요?)$")
            .find(clean) ?: return null
        val rawPrefix = m.groupValues[1].trim()
        val tMode = when {
            Regex("도보|걸어서").containsMatchIn(rawPrefix) -> "WALK"
            rawPrefix.contains("버스") -> "BUS"
            else -> "SUBWAY"
        }
        val place = rawPrefix
            .replace(Regex("^(?:헤이\\s*소타|소타야|소타|지금|여기서|우리|빨리|바로)\\s*"), "")
            .replace(Regex("(?:^|\\s)(?:지하철로|전철로|버스로|대중교통으로|도보로|걸어서|지하철|전철|버스|도보)(?=\\s|$)"), " ")
            .replace(Regex("(?:으로|로|까지|에|좀)$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (place.length !in 2..16 || Regex("^(?:거기|여기|저기|집|안|밖|앞)$").containsMatchIn(place)) return null
        return DeterministicNavCmd("PROPOSE_PLACE_NAV", place, tMode)
    }

    /**
     * Phase 1 of 2-Phase Conversational Navigation (`SOT-203`/`SOT-204`):
     * Atomically executes ONCE per turn, answering with a concise <=16-word route summary + confirmation question.
     */
    private fun proposeDeterministicPlaceRouteAsync(
        context: Context,
        placeQuery: String,
        transportMode: String,
        userSpoken: String,
        callbacks: LiveUiCallbacks
    ) {
        if (!navInFlight.compareAndSet(false, true)) return
        clearSilentTargetWatch()
        mainHandler.post {
            callbacks.onLiveStatusChanged(true, "🧭 Searching route to '$placeQuery'...")
        }
        thread(name = "sota-nav-propose", isDaemon = true) {
            try {
                val searchRes = WayfindingNavigator.searchDestinationCandidates(placeQuery)
                val topCand = searchRes.candidatesRecommended.firstOrNull()
                if (topCand != null) {
                    val (route, _) = WayfindingNavigator.confirmAndBuildRoute(
                        originAddressKo = searchRes.originAddressKo,
                        originLat = searchRes.originLat,
                        originLng = searchRes.originLng,
                        candidate = topCand,
                        preferTransit = transportMode != "WALK" && topCand.distanceMeters >= 500,
                        preferSubwayOnly = transportMode == "SUBWAY"
                    )
                    WayfindingNavigator.persistActiveRoute(context)
                    val proposalSpeech = when {
                        route.subwayRouteStations.size >= 2 -> {
                            val boardStn = route.subwayRouteStations.first()
                            val stops = route.subwayRouteStations.size - 1
                            val walkM = route.firstBoardingPoint?.let {
                                WayfindingNavigator.haversineMeters(searchRes.originLat, searchRes.originLng, it.lat, it.lng)
                            } ?: route.totalDistanceMeters
                            "${topCand.name} 경로예요. ${boardStn}역까지 약 ${walkM}미터 걸어간 뒤 지하철로 ${stops}정거장 이동해요. 안내를 시작할까요?"
                        }
                        route.transitSummaryKo.isNotBlank() ->
                            "${topCand.name}까지 대중교통으로 약 ${topCand.transitMinutes}분 걸리는 경로예요. 안내를 시작할까요?"
                        else ->
                            "${topCand.name}까지 걸어서 약 ${route.estimatedMinutes}분, ${route.totalDistanceMeters}미터 경로예요. 안내를 시작할까요?"
                    }
                    syncSilentContextNoteToLive(
                        "【경로 제안 완료 — 출발 확인 대기 중】 '$proposalSpeech' 안내 완료. 사용자가 '응/출발하자'라고 답하면 시작됩니다."
                    )
                    val snap = latestThumbFrameB64 ?: latestStreamedFrameB64
                    mainHandler.post {
                        callbacks.onNavigationStateChanged()
                        callbacks.onImmediatePrioritySpeech(
                            modeBadge = "ROUTE_PROPOSED",
                            userText = userSpoken,
                            assistantText = proposalSpeech,
                            frameB64 = snap,
                            earcon = EarconKind.TARGET_FOUND
                        )
                    }
                } else {
                    val missKo = "'$placeQuery' 장소를 찾지 못했어요. 역 이름이나 매장 이름을 다시 말씀해 주실래요?"
                    mainHandler.post {
                        callbacks.onImmediatePrioritySpeech(
                            modeBadge = "DESTINATION_SEARCH",
                            userText = userSpoken,
                            assistantText = missKo,
                            frameB64 = latestThumbFrameB64
                        )
                    }
                }
            } finally {
                navInFlight.set(false)
            }
        }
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

        val obsModel = candidateLiveModels[modelAttemptIdx % candidateLiveModels.size]
        watcherSocket = okHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val decl = JSONArray().put(
                    JSONObject()
                        .put("name", "report_search_step")
                        .put("description", "Report immediate blind walking hazard, concrete path guidance, or target search match.")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put(
                                            "matchState",
                                            JSONObject().put("type", "STRING").put(
                                                "description",
                                                "HAZARD_IMMEDIATE | NAV_GUIDANCE | TARGET_FOUND | MOTION_BLUR | NOTHING_RELEVANT"
                                            )
                                        )
                                        .put("observedItemName", JSONObject().put("type", "STRING"))
                                        .put("guidanceKo", JSONObject().put("type", "STRING"))
                                )
                                .put("required", JSONArray().put("matchState").put("observedItemName").put("guidanceKo"))
                        )
                )
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/$obsModel")
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put("mediaResolution", "MEDIA_RESOLUTION_HIGH") // SOT-196: Required to read fine spine titles like 'OKR' & signage!
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are SOTA's real-time O&M safety, wayfinding & object detector for a blind user holding a cane/guide-dog harness. On EVERY frame, IMMEDIATELY call `report_search_step`:\n" +
                                            "1) `HAZARD_IMMEDIATE` (Highest Priority — Intelligent Disobedience): If ANY collision/drop hazard blocks or approaches the user's walking path (kickboard, bollard, pole, parked car, bike, downward/upward stairs, curb drop, closed glass door, red/blinking crosswalk, or stove 'H'), return `HAZARD_IMMEDIATE` with <=14 plain Korean words: [Exact hazard + steps ahead + which safe side & how many steps to step aside — NEVER dodge toward the roadway/curb!].\n" +
                                            "2) `NAV_GUIDANCE`: During walking/navigation, combine GPS remaining meters/compass direction with the visible path (wall/fence shoreline, tactile paving, corner turn, green crosswalk + seconds, or entrance stairs/door) in <=15 plain Korean words.\n" +
                                            "3) `TARGET_FOUND`: Recognize 3D objects by shape AND read fine text/labels; state [Body-relative direction + simple hand/step distance] in <=12 plain Korean words (NO background clutter, NO clock-face jargon)."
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

    fun sendUserPromptAndHighResSnap(
        userText: String,
        callbacks: LiveUiCallbacks,
        onFallbackNeeded: ((String, String?) -> Unit)? = null
    ): Boolean {
        val hiRes = callbacks.captureHighResFrameJpegBase64() ?: callbacks.captureStreamFrameJpegBase64()
        val ws = webSocket
        if (ws == null || !isSetupReady.get()) {
            onFallbackNeeded?.invoke(userText, hiRes)
            return false
        }
        interruptPlaybackBargeIn(blockStaleServerAudio = false)
        // SOT-201 FIX: Explicitly clear stale-audio mute lock & reset turn latch so Double-Tap 1280px response NEVER gets dropped!
        dropStaleAudioUntilUserSpeaks = false
        isInternalVerbatimReadoutTurn = false
        suppressedModelTurnId = -1L
        forcedOpenMicUntilMs = 0L
        turnLoggedLatch.set(false)
        liveTurnInFlight.set(true)
        currentOutputTranscript.clear()
        currentInputTranscript.clear()
        currentInputTranscript.append(userText)
        turnPcmBytesPlayed = 0L
        lastTurnStartMs = System.currentTimeMillis()
        val snapEpoch = ++highResSnapSeq
        if (!hiRes.isNullOrBlank()) {
            latestStreamedFrameB64 = hiRes
            latestThumbFrameB64 = hiRes
            ws.send(
                JSONObject().put(
                    "realtimeInput",
                    JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", hiRes))
                ).toString()
            )
        }
        // SOT-208 FIX: Keep `clientContent` text-only after pushing `realtimeInput.video` so multi-turn state stays 100% clean!
        val parts = JSONArray().put(JSONObject().put("text", userText))
        ws.send(
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    .put("turnComplete", true)
            ).toString()
        )
        if (onFallbackNeeded != null) {
            mainHandler.postDelayed({
                if (highResSnapSeq == snapEpoch &&
                    !turnLoggedLatch.get() &&
                    turnPcmBytesPlayed == 0L &&
                    currentOutputTranscript.isEmpty()
                ) {
                    liveTurnInFlight.set(false)
                    onFallbackNeeded.invoke(userText, hiRes)
                }
            }, 3800L)
        }
        return true
    }

    /**
     * Immediately flushes any in-progress Live turn to `FeedbackLogStore` so tapping `👍/👎` or opening `UC QA & Logs`
     * mid-utterance never misses the active response (`SOT-201`).
     */
    fun flushInProgressTurnIfAny(callbacks: LiveUiCallbacks): Boolean {
        if (currentOutputTranscript.isEmpty() && turnPcmBytesPlayed <= 1200L) return false
        turnLoggedLatch.set(false)
        flushCurrentTurnToQaLog(callbacks, "(즉시저장)")
        return true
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
                ensureKoreNarratorSocket()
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
                            val handVis = args.optBoolean("handVisible", false)
                            val handGuide = args.optString("handRelativeGuideKo", "").trim()
                            val tactileOrder = args.optString("tactileOrderKo", "").trim()
                            val stackedUnder = args.optBoolean("stackedUnderOtherItem", false)
                            val risk = args.optBoolean("spillOrBurnRisk", false)
                            val distKo = when {
                                cm <= 25 -> "바로 앞 한 뼘 거리에"
                                cm <= 65 -> "팔 뻗을 거리에"
                                else -> "팔을 끝까지 뻗을 거리에"
                            }
                            val extractTip = when {
                                stackedUnder -> " 위에 얹힌 물건을 먼저 옆으로 들어 올린 뒤 아래쪽 양옆을 잡으세요."
                                risk -> " 쏟을 수 있으니 바닥 면을 손등으로 살살 쓸어 아랫부분을 잡으세요."
                                else -> ""
                            }
                            val blindSpeech = if (handVis && handGuide.isNotEmpty()) {
                                "$handGuide.$extractTip"
                            } else {
                                val orderPart = if (tactileOrder.isNotEmpty()) " $tactileOrder," else ""
                                "$dir, $distKo$orderPart $item 있어요.$extractTip"
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("verifiedSpeechKo", blindSpeech)
                                        .put("instruction", "색상 단어 없이 위 촉각·손 기준 문장만 그대로 차분히 말씀해 주세요.")
                                )
                            )
                        }
                        "capture_high_res_detail" -> {
                            val hiResB64 = callbacks.captureHighResFrameJpegBase64()
                            latestStreamedFrameB64 = hiResB64
                            if (!hiResB64.isNullOrBlank()) {
                                latestThumbFrameB64 = hiResB64
                                ws.send(
                                    JSONObject().put(
                                        "realtimeInput",
                                        JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", hiResB64))
                                    ).toString()
                                )
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject().put("capturedHighRes", !hiResB64.isNullOrBlank())
                                        .put("instruction", "방금 전달된 1280px 원본에서 100% 선명하게 읽히는 글자·숫자만 말하고, 한 글자라도 흐리거나 불확실하면 절대 추측해 지어내지 말고 '글씨가 작아 정확히 안 보여요, 한 뼘만 더 가까이 비춰주세요'라고 솔직히 답하세요.")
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
                            val rawT = args.optString("targetDescription", "").trim()
                                .replace(Regex("^(?:나|내가|우리|이거|저거)\\s+"), "")
                            val target = stripKoreanWatchTargetParticle(rawT, false).ifBlank { "요청하신 대상" }
                            // SOT-211 Mutual Exclusion: Suppress Auto model reply so Fast-Scan and Auto NEVER overlap!
                            suppressedModelTurnId = currentTurnId
                            if (activeWatchTarget != target) {
                                startSilentTargetWatch(target, 90_000L)
                                SpatialEarconSynthesizer.play(EarconKind.SCANNING_TICK)
                                mainHandler.post {
                                    callbacks.onLiveStatusChanged(true, "🔍 Fast-Scanning '$target' (90s)...")
                                }
                                mainHandler.postDelayed({
                                    if (activeWatchTarget == target && isRunning.get()) {
                                        speakProactiveAlertOverLiveSession("${target} 찾고 있어요. 천천히 주변을 비춰 주세요.", urgentFlush = false)
                                    }
                                }, 1150L)
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject()
                                        .put("status", "FAST_SCAN_OWNED_SILENTLY")
                                        .put("instruction", "전용 고속 탐색기가 이미 음성 안내를 담당하므로 아무 말도 출력하지 마세요.")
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
                            val rawPlace = args.optString("placeQuery", "").trim()
                            val tMode = args.optString("transportMode", "SUBWAY").uppercase()
                            val actualHeard = currentInputTranscript.toString().trim()
                            val lastClause = actualHeard.split(Regex("[.?!~\\n]+")).map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
                            val cleanPlace = extractDeterministicNavCommandKo(lastClause)?.placeQuery?.takeIf { it.isNotBlank() } ?: rawPlace
                            if (lastClause.isEmpty() || cleanPlace.isEmpty()) {
                                fnResponses.put(
                                    JSONObject().put("id", id).put("name", name).put(
                                        "response",
                                        JSONObject()
                                            .put("status", "IGNORED_NO_USER_SPEECH")
                                            .put("instruction", "사용자가 아직 목적지를 말하지 않았습니다. 길안내를 시작하지 말고 현재 공간 안내만 짧게 답하세요.")
                                    )
                                )
                            } else {
                                // SOT-204 FIX: Cancel any pending inputTranscription debounce & lock turnId so search NEVER runs twice!
                                ++navDebounceSeq
                                suppressedModelTurnId = currentTurnId
                                if (handledNavTurnId != currentTurnId) {
                                    handledNavTurnId = currentTurnId
                                    proposeDeterministicPlaceRouteAsync(
                                        context = context,
                                        placeQuery = cleanPlace,
                                        transportMode = tMode,
                                        userSpoken = lastClause,
                                        callbacks = callbacks
                                    )
                                }
                                fnResponses.put(
                                    JSONObject().put("id", id).put("name", name).put(
                                        "response",
                                        JSONObject()
                                            .put("status", "ROUTE_PROPOSAL_HANDLED_LOCALLY")
                                            .put("instruction", "로컬 내비게이션 엔진이 경로 요약과 출발 확인 질문을 음성 안내하므로 중복 대답하지 마세요.")
                                    )
                                )
                            }
                        }
                        "confirm_route_start" -> {
                            ++navDebounceSeq
                            suppressedModelTurnId = currentTurnId
                            if (handledNavTurnId != currentTurnId) {
                                handledNavTurnId = currentTurnId
                                val startSpeech = WayfindingNavigator.activateConfirmedRoute()
                                WayfindingNavigator.persistActiveRoute(context)
                                lastNavCopilotLat = WayfindingNavigator.currentLat
                                lastNavCopilotLng = WayfindingNavigator.currentLng
                                lastProactiveAlertMs = System.currentTimeMillis()
                                mainHandler.post {
                                    callbacks.onNavigationStateChanged()
                                    callbacks.onImmediatePrioritySpeech(
                                        modeBadge = "MISSION_STARTED",
                                        userText = currentInputTranscript.toString().trim().ifBlank { "출발 확정" },
                                        assistantText = startSpeech,
                                        frameB64 = latestThumbFrameB64,
                                        earcon = EarconKind.SIGNAL_GREEN
                                    )
                                }
                            }
                            fnResponses.put(
                                JSONObject().put("id", id).put("name", name).put(
                                    "response",
                                    JSONObject()
                                        .put("status", "STARTED_LOCALLY")
                                        .put("instruction", "출발 안내가 이미 음성 출력되었으므로 중복 대답하지 마세요.")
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
                                    callbacks.onImmediatePrioritySpeech(
                                        modeBadge = "TIMER_ALERT",
                                        userText = "예약 타이머",
                                        assistantText = "예약 알림이에요. $rem",
                                        frameB64 = latestThumbFrameB64,
                                        earcon = EarconKind.TARGET_FOUND
                                    )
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
                val nowChunkMs = System.currentTimeMillis()
                // SOT-204 FIX: Reset stale transcript if >2.2s elapsed since previous speech burst so old noise never bleeds into a new command!
                if (nowChunkMs - lastInputChunkWallMs > 2200L && currentInputTranscript.isNotEmpty()) {
                    currentInputTranscript.clear()
                    currentTurnId++
                }
                lastInputChunkWallMs = nowChunkMs
                dropStaleAudioUntilUserSpeaks = false
                forcedOpenMicUntilMs = 0L
                turnLoggedLatch.set(false)
                liveTurnInFlight.set(true)
                if (currentInputTranscript.isEmpty()) {
                    lastTurnStartMs = nowChunkMs
                    firstTurnOutputMs = 0L
                    isInternalVerbatimReadoutTurn = false
                    interruptPlaybackBargeIn(blockStaleServerAudio = false)
                    mainHandler.post { callbacks.onUserBargeInStopSpeech() }
                    // SOT-210 Zero-Blocking Vision Sync: reuse already-cached frame in 0ms so OkHttp reader thread NEVER blocks on OpenGL/JPEG!
                    val cachedFrame = latestStreamedFrameB64
                    if (!cachedFrame.isNullOrBlank()) {
                        latestThumbFrameB64 = cachedFrame
                        ws.send(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", cachedFrame))
                            ).toString()
                        )
                    }
                }
                currentInputTranscript.append(it)
                val heardSoFar = currentInputTranscript.toString().trim()
                val lastClause = heardSoFar.split(Regex("[.?!~\\n]+")).map { s -> s.trim() }.lastOrNull { s -> s.isNotEmpty() }.orEmpty()
                val myTurnId = currentTurnId
                // SOT-211 Anti-Hallucination Optical Upgrade: Push 1280x960 frame off-thread immediately when user asks about text/dates/authors/prices!
                if (Regex("유통기한|소비기한|제조일|날짜|언제까지|마셔도|먹어도|저자|지음|옮김|누가\\s*썼|글자|글씨|적혀|써\\s*있|읽어|내용|얼마|가격|번호|무슨\\s*약|성분|용량").containsMatchIn(lastClause)) {
                    thread(name = "sota-hires-upgrade", isDaemon = true) {
                        val hi = callbacks.captureHighResFrameJpegBase64()
                        if (!hi.isNullOrBlank() && webSocket === ws && isRunning.get()) {
                            latestStreamedFrameB64 = hi
                            latestThumbFrameB64 = hi
                            ws.send(
                                JSONObject().put(
                                    "realtimeInput",
                                    JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", hi))
                                ).toString()
                            )
                        }
                    }
                }
                extractDeterministicWatchTargetKo(lastClause)?.let { detTarget ->
                    suppressedModelTurnId = myTurnId
                    if (activeWatchTarget != detTarget) {
                        startSilentTargetWatch(detTarget, 90_000L)
                        SpatialEarconSynthesizer.play(EarconKind.SCANNING_TICK)
                        syncSilentContextNoteToLive("【세션 작업 메모리 고정】 🎯진짜 찾는 목표='$detTarget'. 다른 주변 사물과 절대 혼동하지 마세요!")
                        mainHandler.post {
                            callbacks.onLiveStatusChanged(true, "🔍 1024px High-Res Scan ON: '$detTarget'")
                            callbacks.onLiveTranscriptTurn(
                                modeBadge = "SEARCH_ARMED",
                                userText = lastClause,
                                assistantText = "🎯 목표 고정: '$detTarget' 실시간 탐색 시작",
                                latencyMs = 50L,
                                frameB64 = latestThumbFrameB64,
                                speakAloud = false
                            )
                        }
                        // Only speak brief search prompt if target wasn't already found in the very first 1.1s scan!
                        mainHandler.postDelayed({
                            if (activeWatchTarget == detTarget && isRunning.get()) {
                                speakProactiveAlertOverLiveSession("${detTarget} 찾고 있어요. 천천히 주변을 비춰 주세요.", urgentFlush = false)
                            }
                        }, 1150L)
                    }
                }
                if (extractDeterministicNavCommandKo(lastClause) != null) {
                    suppressedModelTurnId = myTurnId
                }
                val navSeq = ++navDebounceSeq
                mainHandler.postDelayed({
                    if (navSeq != navDebounceSeq || handledNavTurnId == myTurnId) return@postDelayed
                    val settledFull = currentInputTranscript.toString().trim().ifBlank { heardSoFar }
                    val settledClause = settledFull.split(Regex("[.?!~\\n]+")).map { s -> s.trim() }.lastOrNull { s -> s.isNotEmpty() }.orEmpty()
                    val navCmd = extractDeterministicNavCommandKo(settledClause) ?: return@postDelayed
                    handledNavTurnId = myTurnId
                    suppressedModelTurnId = myTurnId
                    when (navCmd.kind) {
                        "STOP_NAV" -> {
                            WayfindingNavigator.clearRoute(context)
                            NativeSotaAiClient.startOrClearMission("")
                            clearSilentTargetWatch()
                            callbacks.onNavigationStateChanged()
                            callbacks.onImmediatePrioritySpeech(
                                modeBadge = "NAV_STOPPED",
                                userText = settledClause,
                                assistantText = "네, 길 안내를 종료했어요.",
                                frameB64 = latestThumbFrameB64,
                                earcon = EarconKind.BARGE_IN_ACK
                            )
                        }
                        "CONFIRM_START" -> {
                            val startSpeech = WayfindingNavigator.activateConfirmedRoute()
                            WayfindingNavigator.persistActiveRoute(context)
                            lastNavCopilotLat = WayfindingNavigator.currentLat
                            lastNavCopilotLng = WayfindingNavigator.currentLng
                            lastProactiveAlertMs = System.currentTimeMillis()
                            callbacks.onNavigationStateChanged()
                            callbacks.onImmediatePrioritySpeech(
                                modeBadge = "MISSION_STARTED",
                                userText = settledClause,
                                assistantText = startSpeech,
                                frameB64 = latestThumbFrameB64,
                                earcon = EarconKind.SIGNAL_GREEN
                            )
                        }
                        "SWITCH_MODE", "PROPOSE_PLACE_NAV" -> {
                            proposeDeterministicPlaceRouteAsync(
                                context = context,
                                placeQuery = navCmd.placeQuery,
                                transportMode = navCmd.transportMode,
                                userSpoken = settledClause,
                                callbacks = callbacks
                            )
                        }
                    }
                }, 950L)
                mainHandler.post { callbacks.onLiveInputHearing(lastClause.ifBlank { heardSoFar }) }
            }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.takeIf { it.isNotEmpty() }?.let {
                if (!dropStaleAudioUntilUserSpeaks && suppressedModelTurnId != currentTurnId) {
                    if (firstTurnOutputMs == 0L) firstTurnOutputMs = System.currentTimeMillis()
                    turnLoggedLatch.set(false)
                    liveTurnInFlight.set(true)
                    currentOutputTranscript.append(it)
                }
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null && !dropStaleAudioUntilUserSpeaks && suppressedModelTurnId != currentTurnId) {
                for (i in 0 until parts.length()) {
                    val pObj = parts.optJSONObject(i) ?: continue
                    val partText = pObj.optString("text", "").trim()
                    if (partText.isNotEmpty() && currentOutputTranscript.isEmpty()) {
                        if (firstTurnOutputMs == 0L) firstTurnOutputMs = System.currentTimeMillis()
                        turnLoggedLatch.set(false)
                        currentOutputTranscript.append(partText)
                    }
                    val inline = pObj.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType", "")
                    if (mime.startsWith("audio/pcm")) {
                        val pcmBytes = Base64.decode(inline.optString("data", ""), Base64.DEFAULT)
                        if (pcmBytes.isNotEmpty()) {
                            if (firstTurnOutputMs == 0L) firstTurnOutputMs = System.currentTimeMillis()
                            if (!isInternalVerbatimReadoutTurn) {
                                turnLoggedLatch.set(false)
                            }
                            turnPcmBytesPlayed += pcmBytes.size
                            enqueueAudioPcmNonBlocking(pcmBytes, fromNarrator = false)
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false) || sc.optBoolean("generationComplete", false)) {
                liveTurnInFlight.set(false)
                val finishedTurn = currentTurnId
                if (sc.optBoolean("turnComplete", false)) {
                    currentTurnId++
                }
                if (isInternalVerbatimReadoutTurn) {
                    isInternalVerbatimReadoutTurn = false
                    currentOutputTranscript.clear()
                    turnPcmBytesPlayed = 0L
                    scheduleDrainPendingOutbox()
                    return
                }
                if (suppressedModelTurnId == finishedTurn) {
                    currentOutputTranscript.clear()
                    currentInputTranscript.clear()
                    turnPcmBytesPlayed = 0L
                    turnLoggedLatch.set(true)
                    scheduleDrainPendingOutbox()
                    return
                }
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
        val firstByteAt = firstTurnOutputMs
        firstTurnOutputMs = 0L
        val lat = ((if (firstByteAt > lastTurnStartMs) firstByteAt else System.currentTimeMillis()) - lastTurnStartMs).coerceIn(180L, 6500L)
        val snap = latestThumbFrameB64 ?: latestStreamedFrameB64
        val shouldSpeak = rawOut.isNotEmpty() && modeSuffix.isEmpty()
        val deliver = Runnable {
            callbacks.onLiveTranscriptTurn(
                modeBadge = "LIVE_${currentFocusMode.name}",
                userText = inTxt,
                assistantText = outTxt,
                latencyMs = lat,
                frameB64 = snap,
                speakAloud = shouldSpeak
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver.run() else mainHandler.post(deliver)
    }

    /**
     * Single-Threaded Non-Blocking Audio Actor (`SOT-210`):
     * Exclusively owns `AudioTrack` on one thread (`sota-audio-actor`) in 40ms (`1920B`) slices so:
     * 1) `AudioTrack::write` and `flush/pause/release` NEVER race across threads (0% native `SIGSEGV`/`SIGABRT`!),
     * 2) OkHttp WebSocket reader threads NEVER block waiting on speaker playback!
     */
    private fun initOutputAudioTrack() {
        audioActorQueue.clear()
        val startEpoch = ++audioPlaybackEpoch
        thread(name = "sota-audio-actor", isDaemon = true) {
            var track: AudioTrack? = null
            try {
                val sampleRate = 24_000
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(19_200)
                track = AudioTrack.Builder()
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

                val sliceBytes = 1920 // 40ms @ 24kHz 16-bit mono -> <40ms barge-in reaction!
                while (true) {
                    when (val cmd = audioActorQueue.take()) {
                        is AudioActorCmd.Shutdown -> break
                        is AudioActorCmd.FlushNow -> {
                            try {
                                track.pause()
                                track.flush()
                                track.play()
                            } catch (_: Exception) {}
                        }
                        is AudioActorCmd.EnqueuePcm -> {
                            if (cmd.epoch < startEpoch || cmd.epoch != audioPlaybackEpoch) continue
                            if (!cmd.fromNarrator && (narratorInFlight.get() || activeWatchTarget != null)) continue
                            var offset = 0
                            while (offset < cmd.bytes.size && cmd.epoch == audioPlaybackEpoch && isRunning.get()) {
                                val len = minOf(sliceBytes, cmd.bytes.size - offset)
                                val written = try { track.write(cmd.bytes, offset, len) } catch (_: Exception) { break }
                                if (written <= 0) break
                                val now = System.currentTimeMillis()
                                playbackFinishWallMs = maxOf(now, playbackFinishWallMs) + (written / 48L)
                                offset += written
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track?.pause()
                    track?.flush()
                    track?.release()
                } catch (_: Exception) {}
            }
        }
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
                        // SOT-208 FIX: Stream unclipped full-bandwidth 16kHz voice whenever speaker is quiet (never chop initial consonants like '구' of '구의역'!)
                        val isSpeakerEchoWindow = !wearingHeadset && !inForcedFocusWindow && (nowMs < playbackFinishWallMs + 420L)
                        val b64 = if (!isSpeakerEchoWindow) Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP) else silenceB64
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

                        // Step 0 (SOT-203): Calm, predictable 1-sentence ready greeting (Zero unprompted desk-captioning or hallucinated tool calls!)
                        if (!hasDoneInitialGreetingScan && !liveTurnInFlight.get() && !isCurrentlySpeaking()) {
                            hasDoneInitialGreetingScan = true
                            lastProactiveAlertMs = now
                            mainHandler.post {
                                callbacks.onImmediatePrioritySpeech(
                                    modeBadge = "LIVE_READY",
                                    userText = "",
                                    assistantText = "소타 연결됐어요. 길안내나 확인하실 걸 편하게 말씀해 주세요.",
                                    frameB64 = frameB64,
                                    earcon = EarconKind.SIGNAL_GREEN
                                )
                            }
                            Thread.sleep(1500L)
                            continue
                        }

                        val isConfirmedOutdoorNav = activeRt != null && activeRt.isConfirmedByUser && !activeRt.hasBoardedSubway

                        if (watchTarget != null) {
                            // Mode A: Active 1024px 3D Object & Label Search + P0 Hazard Preemption
                            if (now > watchExpiresAtMs) {
                                clearSilentTargetWatch()
                                mainHandler.post {
                                    callbacks.onImmediatePrioritySpeech(
                                        modeBadge = "WATCH_TIMEOUT",
                                        userText = "$watchTarget 탐색",
                                        assistantText = "아직 $watchTarget 이 보이지 않았어요. 다시 찾으시려면 말씀해 주세요.",
                                        frameB64 = frameB64
                                    )
                                }
                            } else {
                                val secsLeft = ((watchExpiresAtMs - now) / 1000L).coerceAtLeast(1L)
                                mainHandler.post {
                                    callbacks.onLiveStatusChanged(true, "🔍 3D Fast-Scan '$watchTarget'... (${secsLeft}s)")
                                }
                                val watchHiResFrame = callbacks.captureWatchFrameJpegBase64() ?: frameB64
                                runOneSilentVisionWatchCheck(
                                    frameB64 = watchHiResFrame,
                                    watchPrompt = "전맹 시각장애인을 위한 실시간 1024px 탐색 대상: '$watchTarget'. " +
                                        "【절대 규칙: 사용자는 앞이 안 보이므로 '녹색 뚜껑', '고추장 통 밑', '흰색 테이블'처럼 색상이나 옆 물건 글자로 위치를 설명하지 마세요!】 " +
                                        "1) 정면 3걸음 이내 충돌 위험이 있으면 `HAZARD_IMMEDIATE`와 차도 반대쪽 회피 방향을 반환하세요. " +
                                        "2) '$watchTarget'이 보이면 `TARGET_FOUND`와 함께: ① 화면에 사용자의 손이 보이면 그 손 기준 이동 방향·거리(예: '지금 짚으신 앞쪽 통 바로 뒤로 한 뼘 더 넣으세요'), 손이 안 보이면 내 몸 기준 방향+팔 거리+촉각 순서(예: '정면 팔 뻗을 거리, 맨 앞 통 바로 뒤 포개진 두 통 중 아래쪽 통이에요'), ② 다른 물건 아래 깔려 있거나 열린 용기면 어떻게 들어 올리고 잡아야 하는지까지 16단어 이내로 반환하세요. " +
                                        "3) 흔들려 흐리면 `MOTION_BLUR`, 없으면 `NOTHING_RELEVANT`."
                                ) { matchState, _, guidanceKo ->
                                    if (matchState == "HAZARD_IMMEDIATE" && guidanceKo.isNotBlank()) {
                                        val hNow = System.currentTimeMillis()
                                        if (!isSemanticallySimilarGuidanceKo(lastHazardTextKo, guidanceKo, 0.50) || hNow - lastHazardAlertMs >= 25_000L) {
                                            lastHazardAlertMs = hNow
                                            lastHazardTextKo = guidanceKo
                                            playbackFinishWallMs = hNow + 2800L
                                            mainHandler.post {
                                                callbacks.onImmediatePrioritySpeech(
                                                    modeBadge = "HAZARD_ALERT",
                                                    userText = "보행 위험 감지",
                                                    assistantText = guidanceKo,
                                                    frameB64 = watchHiResFrame,
                                                    earcon = EarconKind.HAZARD_ALERT
                                                )
                                            }
                                        }
                                        return@runOneSilentVisionWatchCheck
                                    }
                                    if (activeWatchTarget == null) return@runOneSilentVisionWatchCheck
                                    when (matchState) {
                                        "TARGET_FOUND" -> {
                                            val foundTarget = activeWatchTarget ?: watchTarget
                                            suppressedModelTurnId = currentTurnId
                                            playbackFinishWallMs = System.currentTimeMillis() + 3000L
                                            clearSilentTargetWatch(clearSessionGoalMemory = false)
                                            val easyAlert = "찾았어요! $guidanceKo"
                                            syncSilentContextNoteToLive(
                                                "【발견 완료 & 사후 검증 모드】 방금 '$foundTarget'을 발견해 '$easyAlert'라고 안내했습니다. " +
                                                    "이후 사용자가 물건을 꺼내 보여주면 실제 표지 글자를 읽고 🎯원래 목표('$foundTarget')가 맞는지 검증하세요!"
                                            )
                                            mainHandler.post {
                                                callbacks.onImmediatePrioritySpeech(
                                                    modeBadge = "WATCH_FOUND",
                                                    userText = "$foundTarget 탐색",
                                                    assistantText = easyAlert,
                                                    frameB64 = watchHiResFrame,
                                                    earcon = EarconKind.TARGET_FOUND
                                                )
                                            }
                                        }
                                        "MOTION_BLUR" -> {
                                            val tNow = System.currentTimeMillis()
                                            if (tNow - lastLabelHiddenHintMs > 12_000L) {
                                                lastLabelHiddenHintMs = tNow
                                                mainHandler.post {
                                                    callbacks.onImmediatePrioritySpeech(
                                                        modeBadge = "VIEWFINDING_HINT",
                                                        userText = "$watchTarget 탐색",
                                                        assistantText = "조금만 천천히 비춰 주세요.",
                                                        frameB64 = watchHiResFrame,
                                                        earcon = EarconKind.SCANNING_TICK
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (isConfirmedOutdoorNav && now - lastNavCopilotCheckMs >= 3500L && now >= forcedOpenMicUntilMs) {
                            // Mode B (SOT-203 Event-Driven Navigation Copilot — ZERO repetition when standing still!):
                            val movedSinceLastCheck = WayfindingNavigator.haversineMeters(
                                lastNavCheckLat,
                                lastNavCheckLng,
                                WayfindingNavigator.currentLat,
                                WayfindingNavigator.currentLng
                            )
                            if (sceneChanged || movedSinceLastCheck >= 3) {
                                lastNavCopilotCheckMs = now
                                lastNavCheckLat = WayfindingNavigator.currentLat
                                lastNavCheckLng = WayfindingNavigator.currentLng
                                val navFrame = callbacks.captureWatchFrameJpegBase64() ?: frameB64
                                val liveNavCtx = WayfindingNavigator.buildLiveNavContextForPrompt()
                                runOneSilentVisionWatchCheck(
                                    frameB64 = navFrame,
                                    watchPrompt = "실시간 시각장애인 보행 코파일럿: [경로 상태: $liveNavCtx]. " +
                                        "1) 전방 4걸음 이내 보행 경로를 막는 실질적 위험(킥보드·볼라드·기둥·차량·내리막/오르막 계단·보도턱·닫힌 문·적색/점멸 신호등)이 있을 때만 `HAZARD_IMMEDIATE`로 [몇 걸음 앞 무엇인지 + 차도 반대쪽 어디로 몇 걸음 피할지] 14단어 이내로 반환하세요. " +
                                        "2) 위험이 없고 새로운 갈림길·횡단보도 초록불·역사 출입구가 나타났을 때만 `NAV_GUIDANCE`로 14단어 이내 안내하고, 단순 직진이나 실내 정지 상태면 반드시 `NOTHING_RELEVANT`를 반환하세요!"
                                ) { matchState, _, navGuidanceKo ->
                                    if (navGuidanceKo.isBlank() || isCurrentlySpeaking() || liveTurnInFlight.get()) return@runOneSilentVisionWatchCheck
                                    val tNow = System.currentTimeMillis()
                                    if (matchState == "HAZARD_IMMEDIATE") {
                                        val movedFromHazard = WayfindingNavigator.haversineMeters(
                                            lastHazardLat,
                                            lastHazardLng,
                                            WayfindingNavigator.currentLat,
                                            WayfindingNavigator.currentLng
                                        )
                                        val similar = isSemanticallySimilarGuidanceKo(lastHazardTextKo, navGuidanceKo, 0.50)
                                        if (!similar || (movedFromHazard >= 6 && tNow - lastHazardAlertMs >= 25_000L)) {
                                            lastHazardAlertMs = tNow
                                            lastHazardTextKo = navGuidanceKo
                                            lastHazardLat = WayfindingNavigator.currentLat
                                            lastHazardLng = WayfindingNavigator.currentLng
                                            lastProactiveAlertMs = tNow
                                            syncSilentContextNoteToLive("【보행 위험 경고】 $navGuidanceKo")
                                            mainHandler.post {
                                                callbacks.onImmediatePrioritySpeech(
                                                    modeBadge = "HAZARD_ALERT",
                                                    userText = "전방 위험물 감지",
                                                    assistantText = navGuidanceKo,
                                                    frameB64 = navFrame,
                                                    earcon = EarconKind.HAZARD_ALERT
                                                )
                                            }
                                        }
                                        return@runOneSilentVisionWatchCheck
                                    }
                                    if (matchState == "NAV_GUIDANCE" || matchState == "TARGET_FOUND") {
                                        val movedMeters = WayfindingNavigator.haversineMeters(
                                            lastNavCopilotLat,
                                            lastNavCopilotLng,
                                            WayfindingNavigator.currentLat,
                                            WayfindingNavigator.currentLng
                                        )
                                        val elapsed = tNow - lastProactiveAlertMs
                                        // SOT-204: Guide when user physically walked >=14m OR turned to a genuinely new scene (similarity < 0.45), NEVER repeating identical guidance!
                                        if ((movedMeters >= 14 || (sceneChanged && elapsed >= 11_000L)) &&
                                            elapsed >= 8_500L &&
                                            !isSemanticallySimilarGuidanceKo(lastNavGuidanceKo, navGuidanceKo, 0.45)
                                        ) {
                                            lastProactiveAlertMs = tNow
                                            lastNavGuidanceKo = navGuidanceKo
                                            lastNavCopilotLat = WayfindingNavigator.currentLat
                                            lastNavCopilotLng = WayfindingNavigator.currentLng
                                            syncSilentContextNoteToLive("【보행 진행 체크포인트】 $navGuidanceKo")
                                            mainHandler.post {
                                                callbacks.onImmediatePrioritySpeech(
                                                    modeBadge = "LIVE_NAV_COPILOT",
                                                    userText = "${activeRt?.destination?.name ?: "경로"} 진행 안내",
                                                    assistantText = navGuidanceKo,
                                                    frameB64 = navFrame,
                                                    earcon = EarconKind.SCANNING_TICK
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val sleepMs = when {
                        activeWatchTarget != null -> 750L
                        WayfindingNavigator.activeRoute?.isConfirmedByUser == true -> 1600L
                        else -> 2500L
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
        narratorSetupReady.set(false)
        narratorInFlight.set(false)
        narratorPendingSpeech = null
        try { narratorSocket?.close(1000, "stop") } catch (_: Exception) {}
        narratorSocket = null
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

        ++audioPlaybackEpoch
        audioActorQueue.clear()
        audioActorQueue.offer(AudioActorCmd.Shutdown)
    }
}
