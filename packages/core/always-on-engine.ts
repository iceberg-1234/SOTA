import fs from "node:fs";
import path from "node:path";
import { verifyAndSanitizeSpokenOutput } from "./live-companion-harness.ts";

/**
 * SOTA Unified Always-On Companion Engine v2.0
 *
 * Synthesizes:
 *   1. Anthropic Always-On Primitives: `EventInbox` (single-worker, deduplicating, batching), `TimerScheduler` (follow-ups & schedules),
 *      File-Indexed Memory (`instructions`, `index` + on-demand `notes`, `reportedLedger`, `Dreaming`), `DeferredToolCall`, and `OutboxDispatcher`.
 *   2. arXiv:2606.30306 Persistent-State Governance: 6-Axis State Envelope (`authority`, `scope`, `mutability`, `provenance`,
 *      `recoverability/rollback`, `actionability`), Forward Arc (`Validate` write-gate) + Return Arc (`Update`, `Forget/TTL`, `Audit`, `Rollback`),
 *      `TaskLedger` (stale-commitment expiration), and `TriggerStore` (prospective memory).
 *   3. ArmorTech Background Streaming Patterns: Consent-gated `PERSON` enrollment, scoped context loading, and social-whisper compression.
 */

export type SpatialScope = "HOME" | "OFFICE" | "TRANSIT" | "GLOBAL";
export type StateAuthority = "USER_EXPLICIT" | "DETERMINISTIC_SENSOR" | "MODEL_INFERRED";
export type OutboxPriority = "P0_SAFETY" | "P1_TASK_AND_NAV" | "P2_COMPANION";

export type InboxEventSource =
  | "USER_SPEECH"
  | "SCENE_SHIFT"
  | "GPS_MILESTONE"
  | "TIMER_DUE"
  | "DEFERRED_REPLY";

export interface AlwaysOnInboxEvent {
  id: string;
  source: InboxEventSource;
  dedupKey?: string;
  payload: Record<string, unknown>;
  createdAtMs: number;
  status: "PENDING" | "PROCESSING" | "DONE";
}

export interface AlwaysOnTimer {
  id: string;
  kind: "FOLLOW_UP" | "SCHEDULE";
  labelKo: string;
  dueAtMs: number;
  intervalMs?: number;
  payload: Record<string, unknown>;
  done: boolean;
}

export interface GovernedStateRecord {
  key: string;
  category: "OBJECT" | "PERSON" | "SPACE" | "PREFERENCE";
  valueSummaryKo: string;
  /** 6 Diagnostic Axes (arXiv:2606.30306) */
  authority: StateAuthority;
  scope: SpatialScope;
  mutable: boolean;
  provenance: {
    sourceEventId: string;
    confidence: number;
    verified: boolean;
    consentGranted: boolean;
    updatedAtMs: number;
  };
  expiresAtMs: number | null;
  previousSnapshot?: Omit<GovernedStateRecord, "previousSnapshot">;
}

export interface TaskLedgerEntry {
  taskId: string;
  kind: "NAVIGATION" | "TARGET_SEARCH" | "ACTION_GUIDE";
  goalKo: string;
  progressSummaryKo: string;
  preconditionScope?: SpatialScope;
  expiresAtMs: number;
  status: "OPEN" | "COMPLETED" | "CANCELLED" | "EXPIRED";
}

export interface ProspectiveTrigger {
  triggerId: string;
  conditionType: "VISUAL_MATCH" | "PLACE_ARRIVAL" | "PERSON_SEEN";
  matchKeyword: string;
  actionInstructionKo: string;
  scope: SpatialScope;
  oneShot: boolean;
  fired: boolean;
}

export interface DeferredApprovalRequest {
  requestId: string;
  toolName: string;
  args: Record<string, unknown>;
  promptQuestionKo: string;
  createdAtMs: number;
  status: "WAITING_USER" | "APPROVED" | "REJECTED";
}

export interface OutboxMessage {
  id: string;
  priority: OutboxPriority;
  dedupSignature: string;
  spokenKo: string;
  whisperShortKo?: string;
  createdAtMs: number;
  expiresAtMs: number;
  delivered: boolean;
}

function hasImpossibleCalendarDate(text: string): boolean {
  const m = /(20\d{2})[.\-/년\s]+(\d{1,2})[.\-/월\s]+(\d{1,2})/.exec(text);
  if (!m) return false;
  const y = Number(m[1]);
  const mo = Number(m[2]);
  const d = Number(m[3]);
  const dt = new Date(Date.UTC(y, mo - 1, d));
  return (
    dt.getUTCFullYear() !== y ||
    dt.getUTCMonth() + 1 !== mo ||
    dt.getUTCDate() !== d
  );
}

export class SotaAlwaysOnEngine {
  private readonly persistDir: string | null;
  private readonly inbox: AlwaysOnInboxEvent[] = [];
  private readonly timers = new Map<string, AlwaysOnTimer>();
  private readonly stateStore = new Map<string, GovernedStateRecord>();
  private readonly taskLedger = new Map<string, TaskLedgerEntry>();
  private readonly triggers = new Map<string, ProspectiveTrigger>();
  private readonly reportedLedger = new Map<string, number>(); // signature -> timestampMs
  private readonly outbox: OutboxMessage[] = [];
  private readonly auditLog: string[] = [];
  private pendingDeferred: DeferredApprovalRequest | null = null;
  private userInstructionsKo: string[] = [];
  private currentScope: SpatialScope = "HOME";
  private ambientConversationActive = false;
  private workerLocked = false;

  constructor(persistDir?: string) {
    this.persistDir = persistDir ? path.resolve(persistDir) : null;
    this.loadFromDisk();
  }

  setSpatialScope(scope: SpatialScope): void {
    this.currentScope = scope;
  }

  setAmbientConversationActive(active: boolean): void {
    this.ambientConversationActive = active;
  }

  addUserInstruction(instructionKo: string): void {
    const clean = instructionKo.trim();
    if (clean && !this.userInstructionsKo.includes(clean)) {
      this.userInstructionsKo.push(clean);
      this.persistToDisk();
    }
  }

  // ===========================================================================
  // Module 1 & 2: Durable EventInbox, Single-Worker Batching & TimerScheduler
  // ===========================================================================

  enqueueEvent(params: {
    id?: string;
    source: InboxEventSource;
    dedupKey?: string;
    payload: Record<string, unknown>;
    nowMs?: number;
  }): boolean {
    const now = params.nowMs ?? Date.now();
    if (
      params.dedupKey &&
      this.inbox.some(
        (e) => e.status === "PENDING" && e.dedupKey === params.dedupKey,
      )
    ) {
      return false; // Deduplicated in inbox!
    }
    this.inbox.push({
      id: params.id ?? `evt_${now}_${this.inbox.length + 1}`,
      source: params.source,
      dedupKey: params.dedupKey,
      payload: params.payload,
      createdAtMs: now,
      status: "PENDING",
    });
    this.persistToDisk();
    return true;
  }

  scheduleTimer(timer: Omit<AlwaysOnTimer, "done">): void {
    this.timers.set(timer.id, { ...timer, done: false });
    this.persistToDisk();
  }

  pollDueTimersToInbox(nowMs = Date.now()): number {
    let fired = 0;
    for (const t of this.timers.values()) {
      if (t.done || t.dueAtMs > nowMs) continue;
      this.enqueueEvent({
        source: "TIMER_DUE",
        dedupKey: `timer_${t.id}_${t.dueAtMs}`,
        payload: { timerId: t.id, labelKo: t.labelKo, ...t.payload },
        nowMs,
      });
      if (t.kind === "SCHEDULE" && t.intervalMs && t.intervalMs > 0) {
        t.dueAtMs = nowMs + t.intervalMs;
      } else {
        t.done = true;
      }
      fired++;
    }
    if (fired > 0) this.persistToDisk();
    return fired;
  }

  /**
   * Single-Active-Worker Cycle (Anthropic Primitive #1):
   * Batches all currently PENDING events into one atomic run so concurrent events never race or collide.
   */
  async processPendingRun(
    handler?: (batch: AlwaysOnInboxEvent[]) => Promise<void> | void,
    nowMs = Date.now(),
  ): Promise<{ processedCount: number; deliveredSpeech: string[] }> {
    if (this.workerLocked) {
      return { processedCount: 0, deliveredSpeech: [] };
    }
    this.workerLocked = true;
    try {
      this.pollDueTimersToInbox(nowMs);
      this.expireStaleTasksAndMemories(nowMs);

      const batch = this.inbox.filter((e) => e.status === "PENDING");
      if (batch.length === 0) {
        return { processedCount: 0, deliveredSpeech: [] };
      }
      for (const e of batch) e.status = "PROCESSING";

      for (const ev of batch) {
        this.handleBuiltInStateTransitions(ev, nowMs);
      }
      if (handler) {
        await handler(batch);
      }
      for (const e of batch) e.status = "DONE";

      const deliveredSpeech = this.dispatchOutbox(nowMs);
      this.persistToDisk();
      return { processedCount: batch.length, deliveredSpeech };
    } finally {
      this.workerLocked = false;
    }
  }

  // ===========================================================================
  // Module 3: 6-Axis Governed State Store (Validate -> Update -> Forget -> Rollback)
  // ===========================================================================

  writeGovernedState(params: {
    key: string;
    category: GovernedStateRecord["category"];
    valueSummaryKo: string;
    authority: StateAuthority;
    scope?: SpatialScope;
    confidence?: number;
    consentGranted?: boolean;
    sourceEventId?: string;
    ttlMs?: number | null;
    nowMs?: number;
  }): { accepted: boolean; reason?: string } {
    const now = params.nowMs ?? Date.now();
    const confidence = params.confidence ?? 1.0;

    // Gate 1 (Validate — arXiv 4.2.2): Block write-poisoning from unverified/low-confidence or impossible-date model hallucinations!
    if (params.authority === "MODEL_INFERRED" && confidence < 0.75) {
      this.auditLog.push(`[REJECT_LOW_CONF] ${params.key} (${confidence})`);
      return { accepted: false, reason: "LOW_CONFIDENCE_UNVERIFIED" };
    }
    if (hasImpossibleCalendarDate(params.valueSummaryKo)) {
      this.auditLog.push(`[REJECT_IMPOSSIBLE_DATE] ${params.key}`);
      return { accepted: false, reason: "IMPOSSIBLE_CALENDAR_DATE" };
    }

    // Gate 2 (Privacy & Consent — ArmorTech & arXiv 8.5): Block covert third-party PERSON storage without explicit opt-in consent!
    if (params.category === "PERSON" && params.consentGranted !== true) {
      this.auditLog.push(`[REJECT_NO_CONSENT] PERSON:${params.key}`);
      return { accepted: false, reason: "MISSING_PERSON_CONSENT" };
    }

    const normKey = `${params.category}:${params.key.trim().toLowerCase()}`;
    const existing = this.stateStore.get(normKey);
    if (existing && !existing.mutable && params.authority === "MODEL_INFERRED") {
      return { accepted: false, reason: "IMMUTABLE_BY_MODEL" };
    }

    const prevCopy: Omit<GovernedStateRecord, "previousSnapshot"> | undefined =
      existing
        ? {
            key: existing.key,
            category: existing.category,
            valueSummaryKo: existing.valueSummaryKo,
            authority: existing.authority,
            scope: existing.scope,
            mutable: existing.mutable,
            provenance: { ...existing.provenance },
            expiresAtMs: existing.expiresAtMs,
          }
        : undefined;

    const record: GovernedStateRecord = {
      key: normKey,
      category: params.category,
      valueSummaryKo: params.valueSummaryKo.trim(),
      authority: params.authority,
      scope: params.scope ?? this.currentScope,
      mutable: true,
      provenance: {
        sourceEventId: params.sourceEventId ?? "manual",
        confidence,
        verified: params.authority !== "MODEL_INFERRED" || confidence >= 0.9,
        consentGranted: Boolean(params.consentGranted),
        updatedAtMs: now,
      },
      expiresAtMs: params.ttlMs ? now + params.ttlMs : null,
      previousSnapshot: prevCopy,
    };
    this.stateStore.set(normKey, record);
    this.auditLog.push(`[WRITE_OK] ${normKey} @ ${now}`);
    this.persistToDisk();
    return { accepted: true };
  }

  forgetState(category: GovernedStateRecord["category"], key: string): boolean {
    const normKey = `${category}:${key.trim().toLowerCase()}`;
    const deleted = this.stateStore.delete(normKey);
    if (deleted) {
      this.auditLog.push(`[FORGET] ${normKey}`);
      this.persistToDisk();
    }
    return deleted;
  }

  rollbackState(category: GovernedStateRecord["category"], key: string): boolean {
    const normKey = `${category}:${key.trim().toLowerCase()}`;
    const cur = this.stateStore.get(normKey);
    if (!cur) return false;
    if (!cur.previousSnapshot) {
      this.stateStore.delete(normKey);
      this.auditLog.push(`[ROLLBACK_DELETE] ${normKey}`);
      this.persistToDisk();
      return true;
    }
    this.stateStore.set(normKey, { ...cur.previousSnapshot });
    this.auditLog.push(`[ROLLBACK_RESTORE] ${normKey}`);
    this.persistToDisk();
    return true;
  }

  queryScopedState(query = "", scope = this.currentScope): GovernedStateRecord[] {
    const q = query.trim().toLowerCase();
    return Array.from(this.stateStore.values()).filter((r) => {
      const scopeMatch = r.scope === scope || r.scope === "GLOBAL";
      const textMatch =
        !q ||
        r.key.includes(q) ||
        r.valueSummaryKo.toLowerCase().includes(q);
      return scopeMatch && textMatch;
    });
  }

  /**
   * Off-peak Memory Consolidation ("Dreaming" — Anthropic & arXiv 6.4.4):
   * Prunes expired ephemeral items and compacts old reported signatures so context stays lean.
   */
  runDreamingConsolidation(nowMs = Date.now()): { prunedRecords: number } {
    const prunedRecords = this.expireStaleTasksAndMemories(nowMs);
    for (const [sig, ts] of this.reportedLedger.entries()) {
      if (nowMs - ts > 600_000) this.reportedLedger.delete(sig);
    }
    this.persistToDisk();
    return { prunedRecords };
  }

  // ===========================================================================
  // Task Ledger & Prospective Trigger Store (arXiv 3.2.1 & 3.2.5)
  // ===========================================================================

  upsertTaskCommitment(task: TaskLedgerEntry): void {
    this.taskLedger.set(task.taskId, task);
    this.persistToDisk();
  }

  cancelOrCompleteTask(
    taskId: string,
    status: "COMPLETED" | "CANCELLED",
  ): void {
    const t = this.taskLedger.get(taskId);
    if (t) {
      t.status = status;
      this.persistToDisk();
    }
  }

  getOpenTasks(nowMs = Date.now()): TaskLedgerEntry[] {
    this.expireStaleTasksAndMemories(nowMs);
    return Array.from(this.taskLedger.values()).filter(
      (t) =>
        t.status === "OPEN" &&
        (!t.preconditionScope || t.preconditionScope === this.currentScope),
    );
  }

  registerProspectiveTrigger(trigger: Omit<ProspectiveTrigger, "fired">): void {
    this.triggers.set(trigger.triggerId, { ...trigger, fired: false });
    this.persistToDisk();
  }

  // ===========================================================================
  // Module 4: Deferred Tool Calls & Priority Outbox Dispatcher
  // ===========================================================================

  requestDeferredApproval(params: {
    requestId: string;
    toolName: string;
    args: Record<string, unknown>;
    promptQuestionKo: string;
    nowMs?: number;
  }): void {
    const now = params.nowMs ?? Date.now();
    this.pendingDeferred = {
      ...params,
      createdAtMs: now,
      status: "WAITING_USER",
    };
    this.enqueueOutbox({
      priority: "P1_TASK_AND_NAV",
      dedupSignature: `deferred_${params.requestId}`,
      spokenKo: params.promptQuestionKo,
      nowMs: now,
      ttlMs: 30_000,
    });
  }

  getPendingDeferredApproval(): DeferredApprovalRequest | null {
    return this.pendingDeferred?.status === "WAITING_USER"
      ? this.pendingDeferred
      : null;
  }

  enqueueOutbox(params: {
    priority: OutboxPriority;
    dedupSignature: string;
    spokenKo: string;
    whisperShortKo?: string;
    nowMs?: number;
    ttlMs?: number;
    dedupCooldownMs?: number;
  }): boolean {
    const now = params.nowMs ?? Date.now();
    const cooldown =
      params.dedupCooldownMs ??
      (params.priority === "P0_SAFETY" ? 4_000 : 20_000);
    const lastSpokenAt = this.reportedLedger.get(params.dedupSignature);
    if (lastSpokenAt !== undefined && now - lastSpokenAt < cooldown) {
      return false; // Already reported recently (`reported.md` guard!)
    }

    this.outbox.push({
      id: `out_${now}_${this.outbox.length + 1}`,
      priority: params.priority,
      dedupSignature: params.dedupSignature,
      spokenKo: verifyAndSanitizeSpokenOutput(params.spokenKo),
      whisperShortKo: params.whisperShortKo
        ? verifyAndSanitizeSpokenOutput(params.whisperShortKo)
        : undefined,
      createdAtMs: now,
      expiresAtMs: now + (params.ttlMs ?? 8_000),
      delivered: false,
    });
    return true;
  }

  dispatchOutbox(nowMs = Date.now()): string[] {
    const rank: Record<OutboxPriority, number> = {
      P0_SAFETY: 0,
      P1_TASK_AND_NAV: 1,
      P2_COMPANION: 2,
    };
    const validPending = this.outbox
      .filter((m) => !m.delivered && m.expiresAtMs >= nowMs)
      .sort((a, b) => rank[a.priority] - rank[b.priority]);

    // Mark expired undelivered messages so stale obstacle alerts are never spoken late!
    for (const m of this.outbox) {
      if (!m.delivered && m.expiresAtMs < nowMs) {
        m.delivered = true;
      }
    }

    if (validPending.length === 0) return [];
    // Pacing: deliver P0 alerts immediately, or at most top 1 non-P0 message per run!
    const toDeliver =
      validPending[0].priority === "P0_SAFETY"
        ? validPending.filter((m) => m.priority === "P0_SAFETY")
        : [validPending[0]];

    const spokenList: string[] = [];
    for (const msg of toDeliver) {
      msg.delivered = true;
      this.reportedLedger.set(msg.dedupSignature, nowMs);
      const text =
        this.ambientConversationActive &&
        msg.priority !== "P0_SAFETY" &&
        msg.whisperShortKo
          ? msg.whisperShortKo
          : msg.spokenKo;
      if (text) spokenList.push(text);
    }
    return spokenList;
  }

  /**
   * Lean Session Startup / Resumption Snapshot (Anthropic "Inside the context window"):
   * Mounts ONLY user instructions, scoped index keys, open valid task commitments, and recent reported items!
   */
  buildSessionBootstrapSnapshot(nowMs = Date.now()): string {
    const scopedIndex = this.queryScopedState("", this.currentScope)
      .slice(-10)
      .map((r) => `${r.key.split(":")[1]}=${r.valueSummaryKo}`)
      .join("; ");
    const openTasks = this.getOpenTasks(nowMs)
      .map((t) => `[${t.kind}] ${t.goalKo} (${t.progressSummaryKo})`)
      .join("; ");
    const recentReported = Array.from(this.reportedLedger.keys())
      .slice(-5)
      .join(", ");

    return [
      `[Scope: ${this.currentScope}]`,
      this.userInstructionsKo.length > 0
        ? `User Instructions: ${this.userInstructionsKo.join(" | ")}`
        : "",
      scopedIndex ? `Scoped Memory Index: ${scopedIndex}` : "",
      openTasks ? `Open Task Ledger: ${openTasks}` : "",
      recentReported ? `Recently Reported (Do NOT repeat): ${recentReported}` : "",
    ]
      .filter(Boolean)
      .join("\n");
  }

  private handleBuiltInStateTransitions(
    ev: AlwaysOnInboxEvent,
    nowMs: number,
  ): void {
    if (ev.source === "TIMER_DUE") {
      const label = String(ev.payload.labelKo ?? "");
      if (label) {
        this.enqueueOutbox({
          priority: "P1_TASK_AND_NAV",
          dedupSignature: `timer_${ev.payload.timerId}`,
          spokenKo: label,
          nowMs,
        });
      }
    }

    if (ev.source === "DEFERRED_REPLY" && this.pendingDeferred) {
      const approved = Boolean(ev.payload.approved);
      this.pendingDeferred.status = approved ? "APPROVED" : "REJECTED";
      this.enqueueOutbox({
        priority: "P1_TASK_AND_NAV",
        dedupSignature: `deferred_done_${this.pendingDeferred.requestId}`,
        spokenKo: approved
          ? `${String(ev.payload.confirmSpeechKo ?? "승인하신 작업을 실행했어요.")}`
          : "요청하신 변경을 취소했어요.",
        nowMs,
      });
    }

    // Match Prospective Triggers (`TriggerStore` — arXiv 3.2.5)
    const observedText = String(
      ev.payload.observedText ?? ev.payload.place ?? ev.payload.person ?? "",
    ).toLowerCase();
    if (observedText) {
      for (const trig of this.triggers.values()) {
        if (trig.fired && trig.oneShot) continue;
        if (trig.scope !== "GLOBAL" && trig.scope !== this.currentScope) continue;
        if (observedText.includes(trig.matchKeyword.toLowerCase())) {
          trig.fired = true;
          this.enqueueOutbox({
            priority: "P1_TASK_AND_NAV",
            dedupSignature: `trig_${trig.triggerId}`,
            spokenKo: trig.actionInstructionKo,
            whisperShortKo: trig.matchKeyword,
            nowMs,
          });
        }
      }
    }
  }

  private expireStaleTasksAndMemories(nowMs: number): number {
    let pruned = 0;
    for (const [k, rec] of this.stateStore.entries()) {
      if (rec.expiresAtMs !== null && rec.expiresAtMs <= nowMs) {
        this.stateStore.delete(k);
        pruned++;
      }
    }
    for (const t of this.taskLedger.values()) {
      if (t.status === "OPEN" && t.expiresAtMs <= nowMs) {
        t.status = "EXPIRED";
        pruned++;
      }
    }
    return pruned;
  }

  private persistToDisk(): void {
    if (!this.persistDir) return;
    fs.mkdirSync(this.persistDir, { recursive: true });
    const snapshot = {
      userInstructionsKo: this.userInstructionsKo,
      currentScope: this.currentScope,
      timers: Array.from(this.timers.values()),
      stateStore: Array.from(this.stateStore.values()),
      taskLedger: Array.from(this.taskLedger.values()),
      triggers: Array.from(this.triggers.values()),
    };
    fs.writeFileSync(
      path.join(this.persistDir, "always_on_state.json"),
      JSON.stringify(snapshot, null, 2),
      "utf8",
    );
  }

  private loadFromDisk(): void {
    if (!this.persistDir) return;
    const f = path.join(this.persistDir, "always_on_state.json");
    if (!fs.existsSync(f)) return;
    try {
      const s = JSON.parse(fs.readFileSync(f, "utf8"));
      this.userInstructionsKo = s.userInstructionsKo ?? [];
      this.currentScope = s.currentScope ?? "HOME";
      for (const t of s.timers ?? []) this.timers.set(t.id, t);
      for (const r of s.stateStore ?? []) this.stateStore.set(r.key, r);
      for (const tk of s.taskLedger ?? []) this.taskLedger.set(tk.taskId, tk);
      for (const tr of s.triggers ?? []) this.triggers.set(tr.triggerId, tr);
    } catch {}
  }
}
