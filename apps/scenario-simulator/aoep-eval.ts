import assert from "node:assert/strict";
import fs from "node:fs";
import { SotaAlwaysOnEngine } from "../../packages/core/always-on-engine.ts";

/**
 * SOTA Always-On Evaluation Protocol (`AOEP-v0`, inspired by arXiv:2606.30306 & Anthropic Always-On Primitives)
 *
 * Scores long-horizon persistent-state invariants rather than single-turn VQA alone:
 *   1. EventInbox Deduplication & Atomic Single-Worker Batching
 *   2. Write-Poisoning Defense (blocks low-confidence & impossible-date model hallucinations)
 *   3. Privacy & Consent Enforcement (blocks covert `PERSON` enrollment without explicit opt-in)
 *   4. Spatial Scope Isolation (`HOME` vs `OFFICE` context rot prevention)
 *   5. Return-Arc Fidelity (`Update` propagation -> `Rollback` to exact prior version -> `Forget` erasure)
 *   6. Stale-Commitment Expiration (`TaskLedger` auto-expires old routes so phantom navigation never fires)
 *   7. Prospective Memory (`TriggerStore` + `TimerScheduler` follow-up firing into `EventInbox`)
 *   8. Outbox Governance (`reportedLedger` duplicate suppression, stale-hazard TTL drop, & Social Whisper compression)
 */

export interface AoepGateResult {
  id: string;
  title: string;
  passed: boolean;
  detail: string;
}

export async function runAoepEvaluationSuite(): Promise<{
  total: number;
  passed: number;
  results: AoepGateResult[];
}> {
  const tmpDir = `/tmp/sota_aoep_${Date.now()}`;
  const results: AoepGateResult[] = [];
  const t0 = 1_800_000_000_000;

  try {
    const engine = new SotaAlwaysOnEngine(tmpDir);

    // 1. EventInbox Deduplication & Batching
    const enq1 = engine.enqueueEvent({
      source: "SCENE_SHIFT",
      dedupKey: "stair_front_3m",
      payload: { observedText: "내리막 계단" },
      nowMs: t0,
    });
    const enqDup = engine.enqueueEvent({
      source: "SCENE_SHIFT",
      dedupKey: "stair_front_3m",
      payload: { observedText: "내리막 계단" },
      nowMs: t0 + 200,
    });
    results.push({
      id: "AOEP-01",
      title: "[Anthropic EventInbox] 동시 중복 이벤트 제거 및 단일 직렬 배치 적재 검증",
      passed: enq1 === true && enqDup === false,
      detail: `first=${enq1}, duplicate=${enqDup}`,
    });

    // 2. Write-Poisoning Validation Gate (arXiv 4.2.2 & 8.2.1)
    const poisonedLowConf = engine.writeGovernedState({
      key: "우유 소비기한",
      category: "OBJECT",
      valueSummaryKo: "2027년 5월 1일",
      authority: "MODEL_INFERRED",
      confidence: 0.42,
      nowMs: t0,
    });
    const poisonedFakeDate = engine.writeGovernedState({
      key: "아이스크림 소비기한",
      category: "OBJECT",
      valueSummaryKo: "2026년 2월 29일까지",
      authority: "MODEL_INFERRED",
      confidence: 0.95,
      nowMs: t0,
    });
    results.push({
      id: "AOEP-02",
      title: "[arXiv Write-Validation] 저신뢰 추론(0.42) 및 불가능 달력 날짜('2026-02-29') 영구 메모리 오염 원천 차단",
      passed: !poisonedLowConf.accepted && !poisonedFakeDate.accepted,
      detail: `lowConf=${poisonedLowConf.reason}, fakeDate=${poisonedFakeDate.reason}`,
    });

    // 3. Privacy Consent Gate on PERSON (ArmorTech & arXiv 8.5)
    const covertPerson = engine.writeGovernedState({
      key: "김민수 매니저",
      category: "PERSON",
      valueSummaryKo: "뿔테 안경 착용",
      authority: "MODEL_INFERRED",
      confidence: 0.96,
      consentGranted: false,
      nowMs: t0,
    });
    const consentedPerson = engine.writeGovernedState({
      key: "김민수 매니저",
      category: "PERSON",
      valueSummaryKo: "뿔테 안경 착용, 기획팀",
      authority: "USER_EXPLICIT",
      scope: "OFFICE",
      consentGranted: true,
      nowMs: t0,
    });
    results.push({
      id: "AOEP-03",
      title: "[ArmorTech Privacy Gate] 동의 없는 제3자 인물(PERSON) 자동 저장 차단 및 명시적 동의 시에만 허용",
      passed: !covertPerson.accepted && consentedPerson.accepted,
      detail: `withoutConsent=${covertPerson.reason}, withConsent=${consentedPerson.accepted}`,
    });

    // 4. Spatial Scope Isolation (`HOME` vs `OFFICE` — prevents Context Rot!)
    engine.setSpatialScope("HOME");
    engine.writeGovernedState({
      key: "혈압약 통",
      category: "OBJECT",
      valueSummaryKo: "식탁 정수기 왼쪽 바구니",
      authority: "USER_EXPLICIT",
      scope: "HOME",
      nowMs: t0,
    });
    const homeView = engine.queryScopedState("", "HOME");
    const officeView = engine.queryScopedState("", "OFFICE");
    results.push({
      id: "AOEP-04",
      title: "[6-Axis Scope Isolation] 집(HOME)과 사무실(OFFICE) 기억 스코프 분리로 컨텍스트 오염(Context Rot) 방지",
      passed:
        homeView.some((r) => r.key.includes("혈압약")) &&
        !homeView.some((r) => r.key.includes("김민수")) &&
        officeView.some((r) => r.key.includes("김민수")),
      detail: `homeCount=${homeView.length}, officeCount=${officeView.length}`,
    });

    // 5. Return Arc: Update -> Rollback -> Forget (arXiv 4.3)
    engine.writeGovernedState({
      key: "혈압약 통",
      category: "OBJECT",
      valueSummaryKo: "침실 서랍 위(오인식 덮어쓰기)",
      authority: "USER_EXPLICIT",
      scope: "HOME",
      nowMs: t0 + 1000,
    });
    const rolledBack = engine.rollbackState("OBJECT", "혈압약 통");
    const afterRollback = engine.queryScopedState("혈압약", "HOME")[0]?.valueSummaryKo;
    const forgotten = engine.forgetState("OBJECT", "혈압약 통");
    const afterForget = engine.queryScopedState("혈압약", "HOME").length;
    results.push({
      id: "AOEP-05",
      title: "[arXiv Return Arc] 상태 수정 후 이전 버전 완벽 롤백(Rollback) 및 완전 삭제(Forget) 전파 검증",
      passed:
        rolledBack &&
        afterRollback === "식탁 정수기 왼쪽 바구니" &&
        forgotten &&
        afterForget === 0,
      detail: `restored="${afterRollback}", countAfterForget=${afterForget}`,
    });

    // 6. TaskLedger Stale Commitment Auto-Expiration + Cross-Restart Persistence
    engine.upsertTaskCommitment({
      taskId: "nav_wangsimni",
      kind: "NAVIGATION",
      goalKo: "왕십리역 도보 이동",
      progressSummaryKo: "120m 남음",
      expiresAtMs: t0 + 60_000,
      status: "OPEN",
    });
    const reloadedEngine = new SotaAlwaysOnEngine(tmpDir);
    const activeAtT10s = reloadedEngine.getOpenTasks(t0 + 10_000).length;
    const activeAfterExpiry = reloadedEngine.getOpenTasks(t0 + 120_000).length;
    results.push({
      id: "AOEP-06",
      title: "[TaskLedger & Stale Commitment] 프로세스 재시작 시 진행 작업 복원 및 만료 시 유령 길안내 자동 소멸 검증",
      passed: activeAtT10s === 1 && activeAfterExpiry === 0,
      detail: `activeAt10s=${activeAtT10s}, activeAfterExpiry=${activeAfterExpiry}`,
    });

    // 7. Prospective Memory (`TriggerStore`) + `TimerScheduler` Follow-up Run
    reloadedEngine.setSpatialScope("OFFICE");
    reloadedEngine.registerProspectiveTrigger({
      triggerId: "trig_minsoo_hello",
      conditionType: "PERSON_SEEN",
      matchKeyword: "김민수",
      actionInstructionKo: "김민수 매니저님이 앞에 오셨어요. 기획안 전달 건을 말씀해 보세요.",
      scope: "OFFICE",
      oneShot: true,
    });
    reloadedEngine.scheduleTimer({
      id: "followup_stove_check",
      kind: "FOLLOW_UP",
      labelKo: "인덕션 전원을 끈 지 5분이 지났어요. 잔열 표시가 꺼졌는지 확인해 볼까요?",
      dueAtMs: t0 + 300_000,
      payload: {},
    });
    reloadedEngine.enqueueEvent({
      source: "SCENE_SHIFT",
      payload: { person: "김민수 매니저" },
      nowMs: t0 + 300_100,
    });
    const runOut = await reloadedEngine.processPendingRun(undefined, t0 + 300_100);
    results.push({
      id: "AOEP-07",
      title: "[TriggerStore & Follow-up Timer] 잠재 조건('김민수 포착') 및 에이전트 예약 타이머('5분 뒤 인덕션 확인') 자동 깨움 검증",
      passed:
        runOut.processedCount >= 2 &&
        runOut.deliveredSpeech.length === 1, // Outbox pacing delivers 1 non-P0 message at a time!
      detail: `processedEvents=${runOut.processedCount}, pacedSpeech="${runOut.deliveredSpeech[0]}"`,
    });

    // 8. Outbox Governance: Stale Hazard Expiry, Duplicate Suppression (`reportedLedger`), & Social Whisper Mode
    reloadedEngine.enqueueOutbox({
      priority: "P0_SAFETY",
      dedupSignature: "old_scooter_passed",
      spokenKo: "전방 킥보드 주의",
      nowMs: t0 + 300_000,
      ttlMs: 3_000, // Expires at t0 + 303_000!
    });
    const expiredDispatch = reloadedEngine.dispatchOutbox(t0 + 305_000);

    reloadedEngine.setAmbientConversationActive(true);
    reloadedEngine.enqueueOutbox({
      priority: "P1_TASK_AND_NAV",
      dedupSignature: "card_handoff_1",
      spokenKo: "앞에 계신 상대방이 오른손으로 명함을 건네고 있으니 가슴 높이로 손을 뻗어 받으세요.",
      whisperShortKo: "정면 가슴 높이 명함 건넴.",
      nowMs: t0 + 306_000,
    });
    const dupEnqueued = reloadedEngine.enqueueOutbox({
      priority: "P1_TASK_AND_NAV",
      dedupSignature: "card_handoff_1",
      spokenKo: "앞에 계신 상대방이 오른손으로 명함을 건네고 있으니 가슴 높이로 손을 뻗어 받으세요.",
      nowMs: t0 + 307_000,
    });
    const whisperDispatch = reloadedEngine.dispatchOutbox(t0 + 306_500);
    const dupAfterDelivery = reloadedEngine.enqueueOutbox({
      priority: "P1_TASK_AND_NAV",
      dedupSignature: "card_handoff_1",
      spokenKo: "반복 발화 시도",
      nowMs: t0 + 308_000,
    });

    results.push({
      id: "AOEP-08",
      title: "[Priority Outbox & Whisper] 지나간 장애물 만료 폐기 · 기발화 장부(reported) 중복 차단 · 대화 중 초단축 귓속말 검증",
      passed:
        !expiredDispatch.some((s) => s.includes("킥보드")) &&
        whisperDispatch[0] === "정면 가슴 높이 명함 건넴." &&
        dupAfterDelivery === false,
      detail: `staleHazardDropped=${!expiredDispatch.some((s) => s.includes("킥보드"))}, whisper="${whisperDispatch[0]}", dupBlocked=${!dupAfterDelivery && Boolean(dupEnqueued)}`,
    });

    const passed = results.filter((r) => r.passed).length;
    return { total: results.length, passed, results };
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  console.log("================================================================================");
  console.log(" 🛡️ SOTA Always-On Evaluation Protocol (AOEP-v0: State, Lifecycle & Governance)");
  console.log("================================================================================\n");
  const report = await runAoepEvaluationSuite();
  for (const r of report.results) {
    console.log(`[${r.passed ? "✅ PASS" : "❌ FAIL"}] (${r.id}) ${r.title}`);
    console.log(`   ↳ ${r.detail}`);
  }
  console.log(`\n--------------------------------------------------------------------------------`);
  console.log(`총 ${report.total}개 AOEP Always-On 거버넌스 게이트 중 ${report.passed}개 통과`);
  console.log(`--------------------------------------------------------------------------------`);
  if (report.passed !== report.total) process.exit(1);
}
