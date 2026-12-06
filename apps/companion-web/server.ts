import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { GeminiVisionAgent } from "../../packages/core/gemini-vision-agent.ts";
import {
  getSecretFromKeychainOrEnv,
  KEYCHAIN_SERVICE_GEMINI,
  maskSecretMetadata,
} from "../../packages/core/keychain.ts";
import { coachFingertipToButtonKo } from "../../packages/core/spatial-language.ts";
import { VisualMemoryStore } from "../../packages/core/visual-memory.ts";
import { KoreanSmartReader } from "../../packages/core/smart-reader.ts";
import {
  KOREAN_SUBWAY_LINES,
  KOREAN_SUBWAY_TRANSFER_HUBS,
} from "../../packages/locale-ko-kr/subway-transfer-db.ts";
import {
  KoreaTransitProvider,
  SEOUL_SAMPLE_BUS_STOPS,
} from "../../packages/locale-ko-kr/transit-provider.ts";
import { createKoreanSkillPlugins } from "../../packages/locale-ko-kr/skills.ts";
import { StatefulSkillHarness } from "../../packages/core/agent-harness.ts";
import { InferenceFeedbackStore } from "../../packages/core/feedback-store.ts";
import { VisualPedestrianNavigator } from "../../packages/locale-ko-kr/pedestrian-nav.ts";
import { runFullDaySimulation } from "../scenario-simulator/run-day.ts";
import {
  buildBatchItems,
  diagnoseFailures,
  fetchOrCacheImage,
  type BatchItemResult,
} from "../scenario-simulator/dataset-benchmark.ts";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.join(__dirname, "public");
const BENCHMARK_REPORTS_DIR = path.resolve("benchmarks/reports");
const BENCHMARK_CACHE_DIR = path.resolve("benchmarks/datasets/cache");
const HUMAN_REVIEWS_PATH = path.join(BENCHMARK_REPORTS_DIR, "human-qa-reviews.json");
const INTERACTIVE_EVALS_PATH = path.join(BENCHMARK_REPORTS_DIR, "live_interactive_evals.jsonl");

export function createCompanionServer(feedbackStorePath?: string) {
  const visionAgent = new GeminiVisionAgent();
  const transitProvider = new KoreaTransitProvider();
  const skillHarness = new StatefulSkillHarness(
    createKoreanSkillPlugins(transitProvider),
  );
  const feedbackStore = new InferenceFeedbackStore(feedbackStorePath);
  const pedestrianNav = new VisualPedestrianNavigator();
  const memoryStore = new VisualMemoryStore();
  memoryStore.seedDefaultHomeMemory();
  const smartReader = new KoreanSmartReader();

  async function readJsonBody(req: http.IncomingMessage): Promise<any> {
    const chunks: Buffer[] = [];
    for await (const chunk of req) {
      chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk));
    }
    const raw = Buffer.concat(chunks).toString("utf8");
    return raw ? JSON.parse(raw) : {};
  }

  function sendJson(
    res: http.ServerResponse,
    status: number,
    payload: unknown,
  ): void {
    res.writeHead(status, {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    });
    res.end(JSON.stringify(payload));
  }

  const server = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url ?? "/", "http://localhost");

      if (req.method === "GET" && url.pathname === "/api/status") {
        const key = getSecretFromKeychainOrEnv(
          KEYCHAIN_SERVICE_GEMINI,
          "GEMINI_API_KEY",
        );
        return sendJson(res, 200, {
          app: "SOTA AI Smart Glass Companion (Korea PoC)",
          geminiKeychain: maskSecretMetadata(key),
          transitCoverage: transitProvider.getProviderStatus(),
          tmapKeychain: pedestrianNav.getTmapStatus(),
          harness: {
            stickyMode: skillHarness.getStickyMode(),
            activeCandidateSkills: skillHarness.getActiveCandidateSkillIds(),
            registeredSkills: skillHarness
              .getRegisteredSkills()
              .map((s) => ({ id: s.id, labelKo: s.labelKo, priority: s.priority })),
          },
          subwayLines: Object.values(KOREAN_SUBWAY_LINES),
          transferHubs: KOREAN_SUBWAY_TRANSFER_HUBS,
          sampleBusStops: SEOUL_SAMPLE_BUS_STOPS,
          dailyTimeline: runFullDaySimulation(),
        });
      }

      if (req.method === "GET" && url.pathname === "/api/gemini/health") {
        const check = await visionAgent.checkConnectivity();
        return sendJson(res, 200, check);
      }

      if (
        req.method === "POST" &&
        url.pathname === "/api/transit/subway-check"
      ) {
        const body = await readJsonBody(req);
        const currentLine = String(body.currentLine ?? "2호선");
        const intendedDirectionStation = String(
          body.intendedDirectionStation ?? "교대",
        );
        const observedNextStationOnSign = String(
          body.observedNextStationOnSign ?? "교대",
        );
        const observedScreenDoor = String(body.observedScreenDoor ?? "3-2");
        const transferStationName = String(
          body.transferStationName ?? "교대역",
        );
        const transferTargetLine = String(body.transferTargetLine ?? "3호선");
        const preferElevator = Boolean(body.preferElevator);
        let nextTrainArrivalMinutes = Number(
          body.nextTrainArrivalMinutes ?? 0,
        );
        let arrivalSource: "SEOUL_TOPIS_LIVE" | "SEOUL_EMBEDDED_FALLBACK" =
          "SEOUL_EMBEDDED_FALLBACK";

        if (!body.nextTrainArrivalMinutes) {
          const liveSub = await transitProvider.fetchSeoulSubwayArrivalLive({
            stationName: transferStationName,
            intendedDirectionStation,
          });
          nextTrainArrivalMinutes = liveSub.arrivalMinutes;
          arrivalSource = liveSub.source;
        }

        const platformResult =
          transitProvider.querySubwayPlatformAndTransferGuidance({
            currentLine,
            intendedDirectionStation,
            observedNextStationOnSign,
            observedScreenDoor,
            transferStationName,
            transferTargetLine,
            preferElevator,
            nextTrainArrivalMinutes,
          });

        const corridorSteps = pedestrianNav.getIndoorTransferCorridorPlan({
          stationName: transferStationName,
          fromLine: currentLine,
          toLine: transferTargetLine,
        });

        return sendJson(res, 200, {
          platformResult,
          arrivalSource,
          corridorSteps,
          earcon: platformResult.isCorrectPlatform
            ? "TRANSIT_ARRIVING"
            : "HAZARD_ALERT",
          priority: "P1_NAVIGATION",
        });
      }

      if (req.method === "POST" && url.pathname === "/api/transit/bus-check") {
        const body = await readJsonBody(req);
        const observedArsId = body.observedArsId
          ? String(body.observedArsId)
          : "22-001";
        const targetRouteNumber = String(body.targetRouteNumber ?? "140");
        const intendedDirectionKeyword = String(
          body.intendedDirectionKeyword ?? "양재역",
        );
        const approachingBuses = Array.isArray(body.approachingBuses)
          ? body.approachingBuses
          : [
              { order: 1, routeNumber: "143" },
              {
                order: 2,
                routeNumber: targetRouteNumber,
                doorDistanceMeters: 4,
                isDoorOpen: true,
              },
            ];

        const result =
          body.useLiveSeoulApi !== false
            ? await transitProvider.fetchSeoulBusStopGuidanceLive({
                observedArsId,
                targetRouteNumber,
                intendedDirectionKeyword,
                approachingBusesFromVision: approachingBuses,
              })
            : transitProvider.queryBusStopGuidance({
                observedArsId,
                targetRouteNumber,
                intendedDirectionKeyword,
                approachingBusesFromVision: approachingBuses,
              });

        return sendJson(res, 200, {
          result,
          earcon: result.isCorrectDirection
            ? "TRANSIT_ARRIVING"
            : "HAZARD_ALERT",
          priority: "P1_NAVIGATION",
        });
      }

      if (req.method === "POST" && url.pathname === "/api/kiosk/hand-coach") {
        const body = await readJsonBody(req);
        const spokenGuidance = coachFingertipToButtonKo({
          deltaXCm: Number(body.deltaXCm ?? 3),
          deltaYCm: Number(body.deltaYCm ?? -1),
          targetLabel: String(body.targetLabel ?? "김치찌개 단품(9,000원)"),
        });
        return sendJson(res, 200, {
          spokenGuidance,
          earcon: "TARGET_FOUND",
          priority: "P1_NAVIGATION",
        });
      }

      if (req.method === "POST" && url.pathname === "/api/memory/find") {
        const body = await readJsonBody(req);
        const result = memoryStore.findObjectKo(
          String(body.query ?? "에어팟"),
        );
        return sendJson(res, 200, {
          ...result,
          earcon: result.found ? "TARGET_FOUND" : "SCANNING_TICK",
          priority: "P2_COMPANION",
        });
      }

      if (req.method === "POST" && url.pathname === "/api/reader/expiry") {
        const body = await readJsonBody(req);
        const result = smartReader.summarizeFoodExpiry({
          productName: String(body.productName ?? "서울우유 1L"),
          expiryDateIso: String(body.expiryDateIso ?? "2026-11-18"),
          containerPositionHint: body.containerPositionHint
            ? String(body.containerPositionHint)
            : "위칸 오른쪽",
        });
        return sendJson(res, 200, {
          ...result,
          earcon: result.isExpired ? "HAZARD_ALERT" : "SCANNING_TICK",
          priority: result.isExpired ? "P0_SAFETY" : "P2_COMPANION",
        });
      }

      if (req.method === "POST" && url.pathname === "/api/mission/start") {
        const body = await readJsonBody(req);
        const resMission = skillHarness.startMission(
          String(body.goalText ?? ""),
        );
        return sendJson(res, 200, resMission);
      }

      if (req.method === "POST" && url.pathname === "/api/nav/search") {
        const body = await readJsonBody(req);
        const query = String(body.query ?? "이마트");
        const originLat = Number(body.originLat ?? 37.5006);
        const originLng = Number(body.originLng ?? 127.0364);
        const searchRes = await pedestrianNav.searchDestinationCandidates({
          query,
          originLat,
          originLng,
        });
        return sendJson(res, 200, searchRes);
      }

      if (req.method === "POST" && url.pathname === "/api/nav/confirm") {
        const body = await readJsonBody(req);
        const originAddressKo = String(body.originAddressKo ?? "현재 위치");
        const originLat = Number(body.originLat ?? 37.5006);
        const originLng = Number(body.originLng ?? 127.0364);
        const destination = body.destination;
        const confirmed = await pedestrianNav.buildConfirmedPedestrianRoute({
          originAddressKo,
          originLat,
          originLng,
          destination,
        });
        skillHarness.startMission(
          `${destination.shortAddressKo} (${destination.name})`,
        );
        return sendJson(res, 200, confirmed);
      }

      if (req.method === "POST" && url.pathname === "/api/vision/analyze") {
        const body = await readJsonBody(req);
        if (!body.mode || body.mode === "AUTO") {
          const imageBase64 = body.imageBase64
            ? String(body.imageBase64)
            : undefined;
          const stepRes = await skillHarness.stepFrame(visionAgent, {
            imageBase64,
            imageMimeType: body.imageMimeType ?? "image/jpeg",
            userQuery: body.userQuery ? String(body.userQuery) : undefined,
          });
          const logRecord = feedbackStore.addInferenceRecord({
            id: `inf_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`,
            timestampIso: new Date().toISOString(),
            deviceSource: body.deviceSource === "ANDROID_GLASS_APK"
              ? "ANDROID_GLASS_APK"
              : "WEB_COMPANION",
            model: stepRes.model,
            latencyMs: stepRes.latencyMs,
            detectedMode: stepRes.detectedMode,
            detectedModeLabelKo: stepRes.detectedModeLabelKo,
            activeCandidateSkills: stepRes.activeCandidateSkills,
            extractedSlots: stepRes.extractedSlots,
            spokenKorean: stepRes.spokenKorean,
            imageBase64,
          });
          return sendJson(res, 200, { ...stepRes, logId: logRecord.id, logRecord });
        }
        const response = await visionAgent.analyzeSceneForMode({
          mode: body.mode,
          userQuery: String(
            body.userQuery ?? "지금 내 눈앞에 뭐가 있는지 시계 방향으로 알려줘",
          ),
          imageBase64: body.imageBase64 ? String(body.imageBase64) : undefined,
          imageMimeType: body.imageMimeType ?? "image/jpeg",
          extraContext: body.extraContext
            ? String(body.extraContext)
            : undefined,
        });
        return sendJson(res, 200, response);
      }

      if (req.method === "GET" && url.pathname === "/api/feedback/logs") {
        return sendJson(res, 200, {
          logs: feedbackStore.listRecords(100),
        });
      }

      if (req.method === "POST" && url.pathname === "/api/feedback/update") {
        const body = await readJsonBody(req);
        const updated = feedbackStore.updateFeedback({
          id: String(body.id ?? ""),
          vote: body.vote,
          feedbackText: body.feedbackText,
        });
        if (!updated) {
          return sendJson(res, 404, { error: "Record not found" });
        }
        return sendJson(res, 200, { ok: true, record: updated });
      }

      if (req.method === "POST" && url.pathname === "/api/feedback/sync") {
        const body = await readJsonBody(req);
        const records = Array.isArray(body.records) ? body.records : [];
        const resStats = feedbackStore.mergeDeviceRecords(records);
        return sendJson(res, 200, { ok: true, ...resStats });
      }

      if (req.method === "GET" && url.pathname === "/api/datasets/image") {
        const key = String(url.searchParams.get("key") ?? "").replace(/[^A-Za-z0-9_.-]/g, "");
        const jpgPath = path.join(BENCHMARK_CACHE_DIR, `${key}.jpg`);
        const pngPath = path.join(BENCHMARK_CACHE_DIR, `${key}.png`);
        const targetPath = fs.existsSync(jpgPath) ? jpgPath : fs.existsSync(pngPath) ? pngPath : null;
        if (!targetPath) {
          res.writeHead(404);
          res.end("Not cached");
          return;
        }
        res.writeHead(200, {
          "Content-Type": targetPath.endsWith(".png") ? "image/png" : "image/jpeg",
          "Cache-Control": "public, max-age=86400",
        });
        res.end(fs.readFileSync(targetPath));
        return;
      }

      if (req.method === "GET" && url.pathname === "/api/datasets/items") {
        const limit = Math.min(300, Math.max(20, Number(url.searchParams.get("limit") ?? 180)));
        const pool = await buildBatchItems(1200, 0);
        const evalMap = new Map<string, BatchItemResult>();

        if (fs.existsSync(BENCHMARK_REPORTS_DIR)) {
          const files = fs
            .readdirSync(BENCHMARK_REPORTS_DIR)
            .filter((f) => f.endsWith(".jsonl"))
            .sort();
          for (const f of files) {
            const lines = fs
              .readFileSync(path.join(BENCHMARK_REPORTS_DIR, f), "utf8")
              .split("\n")
              .filter(Boolean);
            for (const line of lines) {
              try {
                const parsed = JSON.parse(line) as BatchItemResult;
                const prev = evalMap.get(parsed.id);
                // Prefer online evaluated results over older offline timeouts; live_interactive_evals sorts after batch_*
                if (
                  !prev ||
                  !parsed.failures.includes("OFFLINE_OR_TIMEOUT") ||
                  f === "live_interactive_evals.jsonl"
                ) {
                  evalMap.set(parsed.id, parsed);
                }
              } catch {}
            }
          }
        }

        let humanReviews: Record<string, { vote: string; note: string; updatedAt: string }> = {};
        if (fs.existsSync(HUMAN_REVIEWS_PATH)) {
          try {
            humanReviews = JSON.parse(fs.readFileSync(HUMAN_REVIEWS_PATH, "utf8"));
          } catch {}
        }

        const joined = pool.map((item) => {
          const ev = evalMap.get(item.id);
          const hasLocalImage = Boolean(
            item.cacheKey &&
              (fs.existsSync(path.join(BENCHMARK_CACHE_DIR, `${item.cacheKey}.jpg`)) ||
                fs.existsSync(path.join(BENCHMARK_CACHE_DIR, `${item.cacheKey}.png`))),
          );
          const isOnlineEval = Boolean(ev && !ev.failures.includes("OFFLINE_OR_TIMEOUT"));
          // Unique majority ground-truth answers (top 5 distinct)
          const gtCounts = new Map<string, number>();
          for (const ans of item.groundTruthAnswers ?? []) {
            const k = ans.trim().toLowerCase();
            if (k) gtCounts.set(k, (gtCounts.get(k) ?? 0) + 1);
          }
          const topGroundTruth = Array.from(gtCounts.entries())
            .sort((a, b) => b[1] - a[1])
            .slice(0, 4)
            .map(([ans, cnt]) => `${ans} (${cnt})`);

          return {
            id: item.id,
            dataset: item.dataset,
            description: item.description,
            userQuery: item.userQuery,
            localImageUrl: hasLocalImage ? `/api/datasets/image?key=${encodeURIComponent(item.cacheKey!)}` : null,
            remoteImageUrl: item.imageUrl ?? null,
            expectedModes: item.expectedModes,
            expectUnanswerable: Boolean(item.expectUnanswerable),
            topGroundTruth,
            evaluated: isOnlineEval,
            result: isOnlineEval ? ev : null,
            humanReview: humanReviews[item.id] ?? null,
          };
        });

        // Sort: Online-evaluated items first (VizWiz photos & WalkVLM interleaved), then cached-photo unevaluated items!
        joined.sort((a, b) => {
          if (a.evaluated !== b.evaluated) return a.evaluated ? -1 : 1;
          if (Boolean(a.localImageUrl) !== Boolean(b.localImageUrl)) return a.localImageUrl ? -1 : 1;
          return a.id.localeCompare(b.id);
        });

        const onlineItems = joined.filter((x) => x.evaluated);
        const passItems = onlineItems.filter((x) => (x.result?.failures.length ?? 0) === 0);
        return sendJson(res, 200, {
          stats: {
            totalPool: pool.length,
            onlineEvaluatedCount: onlineItems.length,
            cleanPassCount: passItems.length,
            cleanPassPct: onlineItems.length
              ? Number(((passItems.length / onlineItems.length) * 100).toFixed(1))
              : 0,
            vizwizOnlineCount: onlineItems.filter((x) => x.dataset === "VIZWIZ_BLIND_VQA").length,
            walkvlmOnlineCount: onlineItems.filter((x) => x.dataset === "WALKVLM_HAZARD").length,
          },
          items: joined.slice(0, limit),
        });
      }

      if (req.method === "POST" && url.pathname === "/api/datasets/run") {
        const body = await readJsonBody(req);
        const targetId = body.id ? String(body.id) : null;
        const count = Math.min(8, Math.max(1, Number(body.count ?? 1)));
        const pool = await buildBatchItems(1200, 0);
        const targets = targetId
          ? pool.filter((x) => x.id === targetId)
          : Array.isArray(body.ids)
            ? pool.filter((x) => body.ids.includes(x.id)).slice(0, count)
            : pool.slice(0, count);

        if (targets.length === 0) {
          return sendJson(res, 404, { error: "Dataset item not found" });
        }

        fs.mkdirSync(BENCHMARK_REPORTS_DIR, { recursive: true });
        const updated: BatchItemResult[] = [];
        for (const item of targets) {
          let b64 = item.imageBase64;
          let mimeType: "image/jpeg" | "image/png" | "image/webp" = "image/jpeg";
          if (!b64 && item.imageUrl) {
            const cached = await fetchOrCacheImage(item.imageUrl, item.cacheKey ?? item.id);
            if (cached) {
              b64 = cached.base64;
              mimeType = cached.mimeType;
            }
          }
          const runHarness = new StatefulSkillHarness(createKoreanSkillPlugins(transitProvider));
          const step = await runHarness.stepFrame(visionAgent, {
            userQuery: item.userQuery,
            imageBase64: b64,
            imageMimeType: mimeType,
          });
          const failures = diagnoseFailures(item, step.ok, step.detectedMode, step.spokenKorean);
          const rec: BatchItemResult = {
            id: item.id,
            dataset: item.dataset,
            ok: step.ok,
            detectedMode: step.detectedMode,
            expectedModes: item.expectedModes,
            expectUnanswerable: Boolean(item.expectUnanswerable),
            latencyMs: step.latencyMs,
            spokenOutput: step.spokenKorean,
            failures,
          };
          fs.appendFileSync(INTERACTIVE_EVALS_PATH, JSON.stringify(rec) + "\n", "utf8");
          updated.push(rec);
        }
        return sendJson(res, 200, { ok: true, updated });
      }

      if (req.method === "POST" && url.pathname === "/api/datasets/review") {
        const body = await readJsonBody(req);
        const id = String(body.id ?? "").trim();
        if (!id) return sendJson(res, 400, { error: "Missing id" });
        fs.mkdirSync(BENCHMARK_REPORTS_DIR, { recursive: true });
        let map: Record<string, any> = {};
        if (fs.existsSync(HUMAN_REVIEWS_PATH)) {
          try {
            map = JSON.parse(fs.readFileSync(HUMAN_REVIEWS_PATH, "utf8"));
          } catch {}
        }
        map[id] = {
          vote: String(body.vote ?? "PASS"),
          note: String(body.note ?? ""),
          updatedAt: new Date().toISOString(),
        };
        fs.writeFileSync(HUMAN_REVIEWS_PATH, JSON.stringify(map, null, 2), "utf8");
        return sendJson(res, 200, { ok: true, review: map[id] });
      }

      if (req.method === "GET" && url.pathname === "/datasets") {
        const htmlPath = path.join(PUBLIC_DIR, "datasets.html");
        const html = fs.readFileSync(htmlPath, "utf8");
        res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
        res.end(html);
        return;
      }

      if (req.method === "GET" && (url.pathname === "/" || url.pathname === "/index.html")) {
        const htmlPath = path.join(PUBLIC_DIR, "index.html");
        const html = fs.readFileSync(htmlPath, "utf8");
        res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
        res.end(html);
        return;
      }

      sendJson(res, 404, { error: "Not found" });
    } catch (err) {
      sendJson(res, 500, {
        error: err instanceof Error ? err.message : "Internal Server Error",
      });
    }
  });

  return server;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number(process.env.PORT ?? 4310);
  const host = process.env.HOST ?? "0.0.0.0";
  const server = createCompanionServer();
  server.listen(port, host, () => {
    console.log(
      `SOTA Smart Glass Companion Server listening on http://127.0.0.1:${port} (LAN & Emulator 10.0.2.2:${port} enabled)`,
    );
  });
}
