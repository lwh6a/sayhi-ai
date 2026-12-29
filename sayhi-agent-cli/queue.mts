// 长任务顺序队列（SH-03）CLI 子命令实现：
// 草稿保存、幂等显式入队、只读查看、撤回未领取、开启/关闭、暂停/恢复领取、单次领取、登记合入证据、基线更新与核对收口。
import { crypto, errOut, out as reply } from './node.mts';
import {
  ID_RE,
  UUID_RE,
  canonical,
  clip,
  hasSecret,
  loadManifest,
  loadProject,
  runUrl,
  type ProjectRecord,
} from './store.mts';
import { loadAutonomyRequest, loadAutonomyState } from './autonomy.mts';
import {
  QUEUE_ACTIVE_STATUSES,
  QUEUE_SCHEMA_VERSION,
  QUEUE_WITHDRAWABLE_STATUSES,
  computeQueueSpecHash,
  listQueueTasks,
  loadQueueControlState,
  loadQueueTask,
  normalizePriority,
  normalizeRequire,
  readRepoGitHeadStatic,
  saveQueueControlState,
  saveQueueTask,
  withQueueLock,
  type BaseVersionSpec,
  type BudgetSpec,
  type DependencySpec,
  type QueueControlState,
  type QueuePriority,
  type QueueStatus,
  type QueueTaskRecord,
} from './queue-store.mts';

export type QueueCliArgs = {
  positional: string[];
  opts: Map<string, string>;
  flags: Set<string>;
};

export type QueueCliContext = {
  fail(message: string, code?: number): never;
  opt(args: QueueCliArgs, name: string): string | undefined;
  need(args: QueueCliArgs, name: string): string;
  readInput(spec: string, maxBytes: number, what: string): Promise<string>;
  maxPromptBytes: number;
};

const out = errOut;

const STATUS_ZH: Record<string, string> = {
  DRAFT: '草稿（未入队）',
  QUEUED: '排队中',
  BLOCKED: '等待前置条件/已阻塞',
  CLAIMING: '领取占位中',
  RUNNING: '正在执行',
  AWAITING_APPROVAL: '待本人审批',
  APPROVED: '已同意（待合入）',
  COMPLETED: '已完成',
  FAILED: '执行异常',
  BUDGET_PAUSED: '预算暂停',
  ABORTED: '已中止',
  REJECTED: '已驳回',
  NEEDS_RECONCILE: '待人工核对',
  WITHDRAWN: '已撤回',
};

const PRIORITY_ZH: Record<QueuePriority, string> = {
  high: '高优先',
  normal: '普通',
  low: '低优先',
};

function statusZh(status: string): string {
  return STATUS_ZH[status] ?? status;
}

function isHistoricalProject(p: ProjectRecord): boolean {
  return p.historical === true || p.archived === true || p.readOnly === true;
}

function requireRegisteredProject(ctx: QueueCliContext, projectId: string): ProjectRecord {
  if (!ID_RE.test(projectId)) ctx.fail('--project 只能包含字母数字与 . _ -');
  const proj = loadProject(projectId);
  if (!proj) ctx.fail(`项目 ${projectId} 未登记，请先执行 project add`);
  return proj;
}

function parseDependsOn(ctx: QueueCliContext, raw: string | undefined, selfId: string): DependencySpec[] {
  if (!raw || !raw.trim()) return [];
  const seen = new Set<string>();
  const outDeps: DependencySpec[] = [];
  for (const part of raw.split(',')) {
    const item = part.trim();
    if (!item) continue;
    const colon = item.indexOf(':');
    const depId = (colon >= 0 ? item.slice(0, colon) : item).trim();
    const reqRaw = colon >= 0 ? item.slice(colon + 1).trim() : 'MERGED';
    const reqUpper = reqRaw.toUpperCase();
    if (!ID_RE.test(depId)) ctx.fail(`依赖标识无效：${depId}`);
    if (depId === selfId) ctx.fail('任务不能依赖自身');
    if (reqUpper !== 'MERGED' && reqUpper !== 'COMPLETED') {
      ctx.fail(`依赖条件无效：${reqRaw || '(空)'}（仅支持 MERGED 或 COMPLETED）`);
    }
    if (seen.has(depId)) continue;
    seen.add(depId);
    outDeps.push({ taskId: depId, require: normalizeRequire(reqUpper) });
  }
  return outDeps;
}

function parsePositiveIntOpt(ctx: QueueCliContext, raw: string | undefined, flag: string): number | undefined {
  if (raw === undefined) return undefined;
  const n = Number(raw.trim());
  if (!Number.isSafeInteger(n) || n <= 0) ctx.fail(`--${flag} 必须是正整数`);
  return n;
}

function parseBudget(ctx: QueueCliContext, args: QueueCliArgs): BudgetSpec {
  const maxTokens = parsePositiveIntOpt(ctx, ctx.opt(args, 'budget-tokens'), 'budget-tokens');
  const maxRuns = parsePositiveIntOpt(ctx, ctx.opt(args, 'budget-runs'), 'budget-runs');
  const costLimit = (ctx.opt(args, 'budget-cost') ?? '').trim();
  const note = (ctx.opt(args, 'budget-note') ?? ctx.opt(args, 'budget') ?? '').trim();
  const softLimitTokens = parsePositiveIntOpt(ctx, ctx.opt(args, 'soft-budget-tokens'), 'soft-budget-tokens');
  const reserveRaw = ctx.opt(args, 'review-reserve-tokens');
  let reviewReserveTokens: number | undefined;
  if (reserveRaw !== undefined) {
    const n = Number(reserveRaw.trim());
    if (!Number.isSafeInteger(n) || n < 0) ctx.fail('--review-reserve-tokens 必须是非负整数');
    reviewReserveTokens = n;
  }
  const includeScheduling = args.flags.has('budget-include-scheduling');
  if (reviewReserveTokens !== undefined && softLimitTokens === undefined) {
    ctx.fail('设置 --review-reserve-tokens 时必须同时指定 --soft-budget-tokens');
  }
  if (softLimitTokens !== undefined && reviewReserveTokens !== undefined && reviewReserveTokens > softLimitTokens) {
    ctx.fail('--review-reserve-tokens 不能超过 --soft-budget-tokens');
  }
  if (includeScheduling && softLimitTokens === undefined) {
    ctx.fail('设置 --budget-include-scheduling 时必须同时指定 --soft-budget-tokens');
  }
  const outBudget: BudgetSpec = {};
  if (maxTokens !== undefined) outBudget.maxTokens = maxTokens;
  if (maxRuns !== undefined) outBudget.maxRuns = maxRuns;
  if (costLimit) outBudget.costLimit = costLimit;
  if (note) outBudget.note = clip(note, 300);
  if (softLimitTokens !== undefined) outBudget.softLimitTokens = softLimitTokens;
  if (reviewReserveTokens !== undefined) outBudget.reviewReserveTokens = reviewReserveTokens;
  if (includeScheduling) outBudget.includeScheduling = true;
  return outBudget;
}

function hasAnySpecOption(args: QueueCliArgs): boolean {
  const keys = [
    'title',
    'goal',
    'goal-file',
    'brief-file',
    'scope',
    'depends-on',
    'priority',
    'deliverables',
    'budget',
    'budget-tokens',
    'budget-runs',
    'budget-cost',
    'budget-note',
    'soft-budget-tokens',
    'review-reserve-tokens',
    'base-branch',
    'base-commit',
    'base',
    'repo',
  ];
  return keys.some((k) => args.opts.has(k)) || args.flags.has('budget-include-scheduling');
}

async function resolveGoal(ctx: QueueCliContext, args: QueueCliArgs): Promise<string> {
  const fileSpec = ctx.opt(args, 'goal-file') ?? ctx.opt(args, 'brief-file');
  if (fileSpec) {
    const raw = await ctx.readInput(fileSpec, ctx.maxPromptBytes, '任务目标');
    return clip(raw.trim(), 6000);
  }
  return clip((ctx.opt(args, 'goal') ?? '').trim(), 6000);
}

function resolveBaseVersion(
  ctx: QueueCliContext,
  args: QueueCliArgs,
  project: ProjectRecord,
  autoDetect: boolean,
): BaseVersionSpec {
  const baseRaw = (ctx.opt(args, 'base') ?? '').trim();
  let branch = (ctx.opt(args, 'base-branch') ?? '').trim();
  let commit = (ctx.opt(args, 'base-commit') ?? '').trim().toLowerCase();
  if (baseRaw) {
    if (/^[a-f0-9]{7,64}$/i.test(baseRaw)) {
      if (!commit) commit = baseRaw.toLowerCase();
    } else if (!branch) {
      branch = baseRaw;
    }
  }
  if (commit && !/^[a-f0-9]{7,64}$/.test(commit)) {
    ctx.fail('--base-commit 必须是 7~64 位十六进制提交哈希');
  }
  if (autoDetect && !branch && !commit) {
    const root = canonical(project.root);
    const head = root ? readRepoGitHeadStatic(root) : undefined;
    if (head) {
      commit = head.commit;
      if (head.branch) branch = head.branch;
    }
  }
  const spec: BaseVersionSpec = {};
  if (branch) spec.branch = branch;
  if (commit) spec.commit = commit;
  return spec;
}

function assertNoSecrets(ctx: QueueCliContext, fields: Record<string, string | undefined>): void {
  for (const [k, v] of Object.entries(fields)) {
    if (v && hasSecret(v)) {
      ctx.fail(`字段 ${k} 疑似包含凭据，拒绝写入队列`);
    }
  }
}

function checkNoCycle(
  ctx: QueueCliContext,
  projectId: string,
  taskId: string,
  dependsOn: DependencySpec[],
): void {
  const all = new Map(listQueueTasks(projectId).map((t) => [t.taskId, t]));
  const visiting = new Set<string>([taskId]);
  const walk = (deps: DependencySpec[]): void => {
    for (const d of deps) {
      if (visiting.has(d.taskId)) {
        ctx.fail(`前置依赖成环（涉及 ${d.taskId}），已拒绝`);
      }
      const next = all.get(d.taskId);
      if (next && next.dependsOn.length > 0) {
        visiting.add(d.taskId);
        walk(next.dependsOn);
        visiting.delete(d.taskId);
      }
    }
  };
  walk(dependsOn);
}

function formatBase(bv: BaseVersionSpec | undefined): string {
  if (!bv) return '未声明';
  if (bv.branch && bv.commit) return `${bv.branch}@${bv.commit.slice(0, 12)}`;
  if (bv.branch) return bv.branch;
  if (bv.commit) return bv.commit.slice(0, 12);
  return '未声明';
}

function formatBudget(b: BudgetSpec | undefined): string {
  if (!b) return '未设上限';
  const parts: string[] = [];
  if (b.maxTokens != null) parts.push(`单任务 Token 硬上限≤${b.maxTokens}（底层未硬支持，将阻止执行）`);
  if (b.softLimitTokens != null) {
    parts.push(
      `单单软上限≤${b.softLimitTokens}` +
        (b.reviewReserveTokens != null && b.reviewReserveTokens > 0 ? `（复核预留 ${b.reviewReserveTokens}）` : ''),
    );
  }
  if (b.maxRuns != null) parts.push(`次数≤${b.maxRuns}`);
  if (b.costLimit) parts.push(`费用≤${b.costLimit}（底层未硬支持，将阻止执行）`);
  if (b.note) parts.push(b.note);
  return parts.length > 0 ? parts.join(' · ') : '未设上限';
}

function controlSummaryLine(ctrl: QueueControlState): string {
  const parts = [
    `自动领取=${ctrl.enabled ? '已开启' : '默认关闭'}`,
    `暂停领取=${ctrl.paused ? `是（${ctrl.pausedReason || '已暂停'}）` : '否'}`,
  ];
  if (ctrl.claimOncePending) parts.push('待消费单次领取=是');
  return parts.join('  ');
}

// ---------- 子命令：draft ----------

async function cmdQueueDraft(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  const project = requireRegisteredProject(ctx, projectId);
  const rawId = ctx.opt(args, 'id');
  const taskId = rawId ?? `q-${crypto.randomUUID().slice(0, 8)}`;
  if (!ID_RE.test(taskId)) ctx.fail('--id 只能包含字母数字与 . _ -（最多 64 字符）');
  const submitKey = (ctx.opt(args, 'key') ?? taskId).trim();
  if (!ID_RE.test(submitKey)) ctx.fail('--key 只能包含字母数字与 . _ -');

  const title = clip((ctx.opt(args, 'title') ?? '').trim(), 120);
  const goal = await resolveGoal(ctx, args);
  const scope = clip((ctx.opt(args, 'scope') ?? '').trim(), 2000);
  const deliverables = clip((ctx.opt(args, 'deliverables') ?? '').trim(), 2000);
  if (!title) ctx.fail('保存草稿需要 --title');
  if (!goal) ctx.fail('保存草稿需要 --goal 或 --goal-file');
  const priority = normalizePriority(ctx.opt(args, 'priority'));
  const dependsOn = parseDependsOn(ctx, ctx.opt(args, 'depends-on'), taskId);
  const budget = parseBudget(ctx, args);
  const baseVersion = resolveBaseVersion(ctx, args, project, true);
  const repoKey = (ctx.opt(args, 'repo') ?? '').trim();
  const allowUpdate = args.flags.has('update');

  assertNoSecrets(ctx, {
    title,
    goal,
    scope,
    deliverables,
    budgetNote: budget.note,
  });

  const specHash = computeQueueSpecHash({
    projectId,
    repoKey,
    title,
    goal,
    scope,
    priority,
    deliverables,
    dependsOn,
    budget,
    baseVersion,
  });

  const saved = await withQueueLock(projectId, () => {
    checkNoCycle(ctx, projectId, taskId, dependsOn);
    const existing = loadQueueTask(projectId, taskId);
    if (existing) {
      if (existing.status !== 'DRAFT') {
        ctx.fail(
          `任务 ${taskId} 当前状态为 ${statusZh(existing.status)}，不能用 draft 修改；请更换新 --id`,
        );
      }
      if (existing.specHash === specHash) {
        return { task: existing, unchanged: true };
      }
      if (!allowUpdate) {
        ctx.fail(
          `草稿 ${taskId} 已存在且内容不同，拒绝静默覆盖；如需更新草稿请显式加 --update，或更换新 --id`,
        );
      }
    }
    const now = new Date().toISOString();
    const record: QueueTaskRecord = {
      version: QUEUE_SCHEMA_VERSION,
      taskId,
      submitKey,
      projectId,
      repoKey,
      title,
      goal,
      scope,
      dependsOn,
      priority,
      deliverables,
      budget,
      baseVersion,
      specHash,
      status: 'DRAFT',
      blockCode: '',
      blockReason: '',
      needsUserAction: false,
      userActionHint: '',
      enqueuedAt: '',
      claimToken: '',
      requestId: '',
      runId: '',
      claimedAt: '',
      dispatchedAt: '',
      dispatchConfirmed: false,
      baseCommitAtClaim: '',
      mergeEvidence: null,
      attemptSeq: existing ? existing.attemptSeq : 0,
      createdAt: existing ? existing.createdAt : now,
      updatedAt: now,
      withdrawnAt: '',
      withdrawReason: '',
      revision: (existing ? existing.revision : 0) + 1,
    };
    saveQueueTask(record);
    return { task: record, unchanged: false };
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(saved, null, 2));
    return;
  }
  out(
    saved.unchanged
      ? `草稿已存在且内容一致（幂等未改动）：${taskId}  状态=${statusZh(saved.task.status)}`
      : `已保存本地草稿：${taskId}  状态=${statusZh(saved.task.status)}（未入队、未启动模型、零计费）`,
  );
  out(`  标题=${saved.task.title}  优先级=${PRIORITY_ZH[saved.task.priority]}  基准=${formatBase(saved.task.baseVersion)}`);
  out(`  预算=${formatBudget(saved.task.budget)}`);
  if (saved.task.budget.maxTokens != null) {
    out('  提示：单任务 Token 硬上限当前未获底层支持，提交后 Hub 领取前将阻止执行；请改用 --budget-runs 或项目级 Token 阈值。');
  }
  if (saved.task.budget.costLimit) {
    out('  提示：精确费用上限当前未获底层硬支持，提交后 Hub 领取前将阻止执行，绝不静默突破。');
  }
  if (isHistoricalProject(project)) {
    out('  注意：该项目已标记为历史/只读项目，仅可保留本地草稿，禁止提交或执行。');
  }
  out(`下一步显式入队命令：node "$CLI" queue submit --project ${projectId} --id ${taskId}`);
}

// ---------- 子命令：submit（幂等显式入队，防重、防静默覆盖） ----------

async function cmdQueueSubmit(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  const project = requireRegisteredProject(ctx, projectId);
  if (isHistoricalProject(project)) {
    ctx.fail(`项目 ${projectId} 为历史/只读项目，禁止提交或执行队列任务`);
  }
  const taskId = ctx.need(args, 'id');
  if (!ID_RE.test(taskId)) ctx.fail('--id 只能包含字母数字与 . _ -');
  const explicitKey = ctx.opt(args, 'key');
  if (explicitKey && !ID_RE.test(explicitKey)) ctx.fail('--key 只能包含字母数字与 . _ -');
  const hasSpec = hasAnySpecOption(args);

  // 若用户在 submit 同时传了规格参数，预先构建用于比对/新建（绝不静默覆盖同键不同内容）
  let inlineSpec:
    | {
        title: string;
        goal: string;
        scope: string;
        deliverables: string;
        priority: QueuePriority;
        dependsOn: DependencySpec[];
        budget: BudgetSpec;
        baseVersion: BaseVersionSpec;
        repoKey: string;
        specHash: string;
      }
    | undefined;

  if (hasSpec) {
    const title = clip((ctx.opt(args, 'title') ?? '').trim(), 120);
    const goal = await resolveGoal(ctx, args);
    const scope = clip((ctx.opt(args, 'scope') ?? '').trim(), 2000);
    const deliverables = clip((ctx.opt(args, 'deliverables') ?? '').trim(), 2000);
    if (!title || !goal) ctx.fail('携带规格参数提交时必须同时提供 --title 与 --goal/--goal-file');
    const priority = normalizePriority(ctx.opt(args, 'priority'));
    const dependsOn = parseDependsOn(ctx, ctx.opt(args, 'depends-on'), taskId);
    const budget = parseBudget(ctx, args);
    const baseVersion = resolveBaseVersion(ctx, args, project, true);
    const repoKey = (ctx.opt(args, 'repo') ?? '').trim();
    assertNoSecrets(ctx, { title, goal, scope, deliverables, budgetNote: budget.note });
    const specHash = computeQueueSpecHash({
      projectId,
      repoKey,
      title,
      goal,
      scope,
      priority,
      deliverables,
      dependsOn,
      budget,
      baseVersion,
    });
    inlineSpec = {
      title,
      goal,
      scope,
      deliverables,
      priority,
      dependsOn,
      budget,
      baseVersion,
      repoKey,
      specHash,
    };
  }

  const result = await withQueueLock(projectId, () => {
    const all = listQueueTasks(projectId);
    const existingById = all.find((t) => t.taskId === taskId);
    const effectiveKey = (explicitKey ?? existingById?.submitKey ?? taskId).trim();
    const conflictByKey = all.find(
      (t) =>
        t.taskId !== taskId &&
        t.submitKey === effectiveKey &&
        QUEUE_ACTIVE_STATUSES.has(t.status),
    );
    if (conflictByKey) {
      const incomingHash = inlineSpec?.specHash ?? existingById?.specHash ?? '';
      if (incomingHash && conflictByKey.specHash === incomingHash) {
        return { task: conflictByKey, deduplicated: true };
      }
      ctx.fail(
        `幂等键 ${effectiveKey} 已关联不同内容的活跃任务 ${conflictByKey.taskId}（状态=${statusZh(conflictByKey.status)}），拒绝静默覆盖`,
      );
    }

    if (existingById) {
      if (existingById.status === 'DRAFT') {
        if (inlineSpec && inlineSpec.specHash !== existingById.specHash) {
          ctx.fail(
            `任务 ${taskId} 已有不同内容的草稿，拒绝在提交时静默覆盖；请先用 queue draft --update 更新或更换新 --id`,
          );
        }
        checkNoCycle(ctx, projectId, taskId, existingById.dependsOn);
        const now = new Date().toISOString();
        const queued: QueueTaskRecord = {
          ...existingById,
          submitKey: effectiveKey,
          status: 'QUEUED',
          blockCode: '',
          blockReason: '',
          needsUserAction: false,
          userActionHint: '',
          enqueuedAt: existingById.enqueuedAt || now,
          updatedAt: now,
          revision: existingById.revision + 1,
        };
        saveQueueTask(queued);
        return { task: queued, deduplicated: false };
      }

      if (QUEUE_ACTIVE_STATUSES.has(existingById.status)) {
        if (inlineSpec && inlineSpec.specHash !== existingById.specHash) {
          ctx.fail(
            `任务 ${taskId} 已在队列中（状态=${statusZh(existingById.status)}）且提交内容不同，拒绝静默覆盖；请更换新 --id 或先撤回未领取项`,
          );
        }
        return { task: existingById, deduplicated: true };
      }

      ctx.fail(
        `任务 ${taskId} 当前处于终态/已撤回（${statusZh(existingById.status)}），不能直接重复提交或覆盖；请使用新 --id 创建`,
      );
    }

    if (!inlineSpec) {
      ctx.fail(`草稿 ${taskId} 不存在；请先用 queue draft --project ${projectId} --id ${taskId} 创建草稿`);
    }
    checkNoCycle(ctx, projectId, taskId, inlineSpec.dependsOn);
    const now = new Date().toISOString();
    const created: QueueTaskRecord = {
      version: QUEUE_SCHEMA_VERSION,
      taskId,
      submitKey: effectiveKey,
      projectId,
      repoKey: inlineSpec.repoKey,
      title: inlineSpec.title,
      goal: inlineSpec.goal,
      scope: inlineSpec.scope,
      dependsOn: inlineSpec.dependsOn,
      priority: inlineSpec.priority,
      deliverables: inlineSpec.deliverables,
      budget: inlineSpec.budget,
      baseVersion: inlineSpec.baseVersion,
      specHash: inlineSpec.specHash,
      status: 'QUEUED',
      blockCode: '',
      blockReason: '',
      needsUserAction: false,
      userActionHint: '',
      enqueuedAt: now,
      claimToken: '',
      requestId: '',
      runId: '',
      claimedAt: '',
      dispatchedAt: '',
      dispatchConfirmed: false,
      baseCommitAtClaim: '',
      mergeEvidence: null,
      attemptSeq: 0,
      createdAt: now,
      updatedAt: now,
      withdrawnAt: '',
      withdrawReason: '',
      revision: 1,
    };
    saveQueueTask(created);
    return { task: created, deduplicated: false };
  });

  const ctrl = loadQueueControlState(projectId);
  if (args.flags.has('json')) {
    reply(JSON.stringify({ ...result, control: ctrl }, null, 2));
    return;
  }
  if (result.deduplicated) {
    out(
      `幂等命中：任务 ${result.task.taskId} 已在队列中（状态=${statusZh(result.task.status)}），未创建重复活单或重复请求。`,
    );
  } else {
    out(`已显式入队：${result.task.taskId}  状态=${statusZh(result.task.status)}  优先级=${PRIORITY_ZH[result.task.priority]}`);
  }
  out(`当前队列控制：${controlSummaryLine(ctrl)}`);
  if (!ctrl.enabled && !ctrl.claimOncePending) {
    out(`提示：队列默认关闭，Hub 不会偷偷执行。需要领取时请显式执行：`);
    out(`  开启顺序领取：node "$CLI" queue enable --project ${projectId}`);
    out(`  或仅单次领取：node "$CLI" queue claim --project ${projectId}`);
  }
  out(`如需撤回未领取项：node "$CLI" queue withdraw --project ${projectId} --id ${result.task.taskId}`);
}

// ---------- 子命令：list / show（严格只读，零写入、零模型调用） ----------

function cmdQueueList(ctx: QueueCliContext, args: QueueCliArgs): void {
  const projectId = ctx.need(args, 'project');
  const project = requireRegisteredProject(ctx, projectId);
  const ctrl = loadQueueControlState(projectId);
  const tasks = listQueueTasks(projectId);
  if (args.flags.has('json')) {
    reply(
      JSON.stringify(
        {
          projectId,
          historical: isHistoricalProject(project),
          control: ctrl,
          tasks,
        },
        null,
        2,
      ),
    );
    return;
  }
  out(`项目 ${projectId}${isHistoricalProject(project) ? '（历史/只读项目，禁止执行队列）' : ''}  ${controlSummaryLine(ctrl)}`);
  if (tasks.length === 0) {
    out('当前没有队列草稿或任务。');
    return;
  }
  for (const t of tasks) {
    const depStr =
      t.dependsOn.length > 0
        ? `依赖=[${t.dependsOn.map((d) => `${d.taskId}:${d.require}`).join(',')}]`
        : '无依赖';
    const runStr = t.dispatchConfirmed && t.runId ? `run=${t.runId.slice(0, 12)}` : '未生成工单';
    const blockStr = t.blockReason ? `  阻塞=${t.blockReason}` : '';
    const userStr = t.needsUserAction ? '  [需本人处理]' : '';
    out(
      `  ${t.taskId}\t${statusZh(t.status)}\t${PRIORITY_ZH[t.priority]}\t${t.title}\t${depStr}\t${runStr}${userStr}${blockStr}`,
    );
  }
}

function cmdQueueShow(ctx: QueueCliContext, args: QueueCliArgs): void {
  const projectId = ctx.need(args, 'project');
  requireRegisteredProject(ctx, projectId);
  const taskId = ctx.need(args, 'id');
  const task = loadQueueTask(projectId, taskId);
  if (!task) ctx.fail(`队列任务 ${taskId} 不存在`);
  if (args.flags.has('json')) {
    reply(JSON.stringify(task, null, 2));
    return;
  }
  out(`任务标识：${task.taskId}（幂等键=${task.submitKey}）`);
  out(`状态：${statusZh(task.status)}${task.needsUserAction ? '  [需本人处理]' : ''}`);
  out(`标题：${task.title}`);
  out(`目标：${task.goal}`);
  if (task.scope) out(`变更范围：${task.scope}`);
  if (task.deliverables) out(`交付物：${task.deliverables}`);
  out(`优先级：${PRIORITY_ZH[task.priority]}  基准版本：${formatBase(task.baseVersion)}`);
  out(`预算：${formatBudget(task.budget)}`);
  if (task.dependsOn.length > 0) {
    out(`前置依赖：${task.dependsOn.map((d) => `${d.taskId}（需${d.require === 'MERGED' ? '实际合入' : '完成'}）`).join('、')}`);
  }
  if (task.blockReason) out(`阻塞原因（${task.blockCode || '-'}）：${task.blockReason}`);
  if (task.userActionHint) out(`待办提示：${task.userActionHint}`);
  if (task.mergeEvidence) {
    out(`已登记合入提交：${task.mergeEvidence.commitSha.slice(0, 12)}（分支=${task.mergeEvidence.branch || '-'}）`);
  }
  if (task.dispatchConfirmed && task.runId) {
    out(`关联工单：${task.runId}`);
    out(`详情与审批链接：${runUrl(projectId, task.runId)}`);
  }
  if (task.status === 'DRAFT') {
    out(`可复制入队命令：node "$CLI" queue submit --project ${projectId} --id ${task.taskId}`);
  } else if (QUEUE_WITHDRAWABLE_STATUSES.has(task.status)) {
    out(`可复制撤回命令：node "$CLI" queue withdraw --project ${projectId} --id ${task.taskId}`);
  } else if (task.status === 'NEEDS_RECONCILE') {
    out(`可复制核对命令：node "$CLI" queue reconcile --project ${projectId} --id ${task.taskId} --action check`);
  }
}

// ---------- 子命令：withdraw（仅撤回未领取，与 claim 互斥） ----------

async function cmdQueueWithdraw(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  requireRegisteredProject(ctx, projectId);
  const taskId = ctx.need(args, 'id');
  const reason = clip((ctx.opt(args, 'reason') ?? '本机显式撤回').trim(), 300);

  const updated = await withQueueLock(projectId, () => {
    const task = loadQueueTask(projectId, taskId);
    if (!task) ctx.fail(`队列任务 ${taskId} 不存在`);
    if (task.status === 'WITHDRAWN') {
      return { task, already: true };
    }
    if (!QUEUE_WITHDRAWABLE_STATUSES.has(task.status)) {
      ctx.fail(
        `任务 ${taskId} 当前状态为 ${statusZh(task.status)}（已进入领取/执行或终态），不能撤回；` +
          '队列撤回只作用于未领取项，如需处理正在执行的工单请核查原工单并走原单中止/run resume 流程',
      );
    }
    const now = new Date().toISOString();
    const next: QueueTaskRecord = {
      ...task,
      status: 'WITHDRAWN',
      blockCode: '',
      blockReason: '',
      needsUserAction: false,
      userActionHint: '',
      withdrawnAt: now,
      withdrawReason: reason,
      updatedAt: now,
      revision: task.revision + 1,
    };
    saveQueueTask(next);
    return { task: next, already: false };
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(updated, null, 2));
    return;
  }
  out(
    updated.already
      ? `任务 ${taskId} 已处于已撤回状态（幂等）。`
      : `已撤回未领取任务 ${taskId}（原因：${reason}）；Hub 后续不会领取它。`,
  );
}

// ---------- 子命令：enable / disable / pause / resume / claim ----------

async function cmdQueueControl(
  ctx: QueueCliContext,
  args: QueueCliArgs,
  action: 'enable' | 'disable' | 'pause' | 'resume' | 'claim',
): Promise<void> {
  const projectId = ctx.need(args, 'project');
  const project = requireRegisteredProject(ctx, projectId);
  if ((action === 'enable' || action === 'claim') && isHistoricalProject(project)) {
    ctx.fail(`项目 ${projectId} 为历史/只读项目，禁止开启队列或领取任务`);
  }
  const reason = clip((ctx.opt(args, 'reason') ?? '').trim(), 200);

  const next = await withQueueLock(projectId, () => {
    const cur = loadQueueControlState(projectId);
    if (action === 'claim' && cur.paused) {
      ctx.fail('当前队列处于暂停领取状态，拒绝单次领取；请先执行 queue resume 后再试');
    }
    const now = new Date().toISOString();
    const updated: QueueControlState = {
      ...cur,
      version: QUEUE_SCHEMA_VERSION,
      projectId,
      enabled: action === 'enable' ? true : action === 'disable' ? false : cur.enabled,
      paused: action === 'pause' ? true : action === 'resume' ? false : cur.paused,
      pausedAt: action === 'pause' ? now : action === 'resume' ? '' : cur.pausedAt,
      pausedReason:
        action === 'pause'
          ? reason || '本机显式暂停领取'
          : action === 'resume'
            ? ''
            : cur.pausedReason,
      claimOncePending:
        action === 'claim'
          ? true
          : action === 'disable' || action === 'pause'
            ? false
            : cur.claimOncePending,
      claimOnceRequestedAt:
        action === 'claim'
          ? now
          : action === 'disable' || action === 'pause'
            ? ''
            : cur.claimOnceRequestedAt,
      revision: cur.revision + 1,
      updatedAt: now,
    };
    saveQueueControlState(updated);
    return updated;
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(next, null, 2));
    return;
  }
  if (action === 'enable') {
    out(`已显式开启项目 ${projectId} 队列自动顺序领取（仅作用于已入队且满足前置条件的任务，草稿永不启动）。`);
  } else if (action === 'disable') {
    out(`已关闭项目 ${projectId} 队列自动领取；正在运行的工单不受影响，原有单工单 autonomy submit 照常可用。`);
  } else if (action === 'pause') {
    out(`已暂停项目 ${projectId} 领取新任务（原因：${next.pausedReason}）。注意：此操作不中止当前正在执行的工单。`);
  } else if (action === 'resume') {
    out(`已恢复项目 ${projectId} 队列领取状态（当前：${controlSummaryLine(next)}）。`);
  } else {
    out(`已登记项目 ${projectId} 单次领取请求：Hub 下轮将至多领取 1 条就绪任务，不会自动开启持续领取。`);
  }
}

// ---------- 子命令：mark-merged / update-base / reconcile ----------

async function cmdQueueMarkMerged(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  requireRegisteredProject(ctx, projectId);
  const taskId = ctx.need(args, 'id');
  const commitSha = ctx.need(args, 'commit').trim().toLowerCase();
  if (!/^[a-f0-9]{40,64}$/.test(commitSha)) {
    ctx.fail('--commit 必须是完整的 40~64 位小写 Git 提交哈希');
  }
  const branch = (ctx.opt(args, 'branch') ?? '').trim();
  const note = clip((ctx.opt(args, 'note') ?? '').trim(), 300);

  const updated = await withQueueLock(projectId, () => {
    const task = loadQueueTask(projectId, taskId);
    if (!task) ctx.fail(`队列任务 ${taskId} 不存在`);
    if (task.status !== 'APPROVED' && task.status !== 'COMPLETED') {
      ctx.fail(`任务 ${taskId} 状态为 ${statusZh(task.status)}，仅允许已同意或已完成的任务登记合入证据`);
    }
    const claimBase = (task.baseCommitAtClaim ?? '').trim().toLowerCase();
    if (!/^[a-f0-9]{40,64}$/.test(claimBase)) {
      ctx.fail(`任务 ${taskId} 缺少有效的领取基准提交，无法登记可核对合入证据`);
    }
    if (claimBase === commitSha) {
      ctx.fail('合入提交不能等于该任务领取前的旧基线提交，拒绝登记假合入');
    }
    const expectedBranch = (task.baseVersion?.branch ?? '').trim();
    if (branch && expectedBranch && branch !== expectedBranch) {
      ctx.fail(`合入分支（${branch}）与任务声明基准分支（${expectedBranch}）不一致，拒绝登记`);
    }
    const now = new Date().toISOString();
    const next: QueueTaskRecord = {
      ...task,
      mergeEvidence: { commitSha, branch, verifiedAt: now, note },
      updatedAt: now,
      revision: task.revision + 1,
    };
    saveQueueTask(next);
    return next;
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(updated, null, 2));
    return;
  }
  out(
    `已为任务 ${taskId} 登记合入证据 commit=${commitSha.slice(0, 12)}；Hub 放行下游前仍会核对目标仓库真实 HEAD 历史与匹配基线。`,
  );
}

async function cmdQueueUpdateBase(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  const project = requireRegisteredProject(ctx, projectId);
  const taskId = ctx.need(args, 'id');
  for (const flag of ['base', 'base-branch', 'base-commit']) {
    const raw = ctx.opt(args, flag);
    if (raw !== undefined && !raw.trim()) {
      ctx.fail(`--${flag} 不能为空`);
    }
  }
  const patch = resolveBaseVersion(ctx, args, project, false);
  if (!patch.branch && !patch.commit) {
    ctx.fail('更新基准版本必须显式提供 --base-commit 或 --base-branch（绝不自动猜基线）');
  }

  const updated = await withQueueLock(projectId, () => {
    const task = loadQueueTask(projectId, taskId);
    if (!task) ctx.fail(`队列任务 ${taskId} 不存在`);
    if (!QUEUE_WITHDRAWABLE_STATUSES.has(task.status)) {
      ctx.fail(`任务 ${taskId} 状态为 ${statusZh(task.status)}，已领取或终态任务不能修改基准版本`);
    }
    const prevBranch = (task.baseVersion?.branch ?? '').trim();
    const prevCommit = (task.baseVersion?.commit ?? '').trim().toLowerCase();
    if (patch.branch && !patch.commit && prevCommit && patch.branch !== prevBranch) {
      ctx.fail('任务已锁定基准提交，变更基准分支时必须同时显式提供 --base-commit');
    }
    const baseVersion: BaseVersionSpec = {};
    const nextBranch = patch.branch || prevBranch;
    const nextCommit = patch.commit || prevCommit;
    if (nextBranch) baseVersion.branch = nextBranch;
    if (nextCommit) baseVersion.commit = nextCommit;
    const nextSpecHash = computeQueueSpecHash({
      projectId: task.projectId,
      repoKey: task.repoKey,
      title: task.title,
      goal: task.goal,
      scope: task.scope,
      priority: task.priority,
      deliverables: task.deliverables,
      dependsOn: task.dependsOn,
      budget: task.budget,
      baseVersion,
    });
    const now = new Date().toISOString();
    const nextStatus: QueueStatus = task.status === 'BLOCKED' ? 'QUEUED' : task.status;
    const next: QueueTaskRecord = {
      ...task,
      baseVersion,
      specHash: nextSpecHash,
      status: nextStatus,
      blockCode: '',
      blockReason: '',
      needsUserAction: false,
      userActionHint: '',
      updatedAt: now,
      revision: task.revision + 1,
    };
    saveQueueTask(next);
    return next;
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(updated, null, 2));
    return;
  }
  out(`已显式更新任务 ${taskId} 的基准版本为 ${formatBase(updated.baseVersion)}，状态=${statusZh(updated.status)}。`);
}

async function cmdQueueReconcile(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const projectId = ctx.need(args, 'project');
  requireRegisteredProject(ctx, projectId);
  const taskId = ctx.need(args, 'id');
  const action = ctx.need(args, 'action').trim().toLowerCase();
  if (action !== 'check' && action !== 'withdraw') {
    ctx.fail('--action 必须是 check（回查既有回执）或 withdraw（确认未发出并撤回）');
  }

  const updated = await withQueueLock(projectId, () => {
    const task = loadQueueTask(projectId, taskId);
    if (!task) ctx.fail(`队列任务 ${taskId} 不存在`);
    if (task.status !== 'NEEDS_RECONCILE' && task.status !== 'CLAIMING') {
      ctx.fail(`任务 ${taskId} 当前状态为 ${statusZh(task.status)}，无需核对收口`);
    }
    const now = new Date().toISOString();
    const rid = task.runId;
    const validRid = Boolean(rid && UUID_RE.test(rid));
    const hasManifest = Boolean(validRid && loadManifest(projectId, rid));
    const hasReq = Boolean(validRid && loadAutonomyRequest(projectId, rid));
    const hasState = Boolean(validRid && loadAutonomyState(projectId, rid));
    const hasDispatch = task.dispatchConfirmed || hasReq || hasState;
    const receipts: string[] = [];
    if (hasManifest) receipts.push('manifest');
    if (hasReq) receipts.push('autonomy/request');
    if (hasState) receipts.push('autonomy/state');

    if (action === 'withdraw') {
      if (hasDispatch) {
        const evidence = receipts.length > 0 ? receipts.join('+') : 'dispatchConfirmed';
        ctx.fail(
          `任务 ${taskId} 已存在下游派单或执行回执（run=${rid || '无'}，证据=${evidence}），禁止标为已撤回；` +
            `请改用：node "$CLI" queue reconcile --project ${projectId} --id ${taskId} --action check 转入只读回查态`,
        );
      }
      const withdrawn: QueueTaskRecord = {
        ...task,
        status: 'WITHDRAWN',
        blockCode: '',
        blockReason: '',
        needsUserAction: false,
        userActionHint: '',
        withdrawnAt: now,
        withdrawReason: '人工核对确认未收到请求后撤回（未重跑）',
        updatedAt: now,
        revision: task.revision + 1,
      };
      saveQueueTask(withdrawn);
      return { task: withdrawn, confirmed: false };
    }

    if (hasDispatch) {
      const recovered: QueueTaskRecord = {
        ...task,
        status: 'RUNNING',
        dispatchConfirmed: true,
        dispatchedAt: task.dispatchedAt || now,
        blockCode: '',
        blockReason: '',
        needsUserAction: false,
        userActionHint: '',
        updatedAt: now,
        revision: task.revision + 1,
      };
      saveQueueTask(recovered);
      return { task: recovered, confirmed: true };
    }
    return { task, confirmed: false };
  });

  if (args.flags.has('json')) {
    reply(JSON.stringify(updated, null, 2));
    return;
  }
  if (action === 'withdraw') {
    out(`已按人工核对结果将任务 ${taskId} 标记为已撤回，不会重跑收费步骤。`);
  } else if (updated.confirmed) {
    out(`核对通过：已找到既有工单与调度回执（run=${updated.task.runId}），已转入只读回查态，未重复派单。`);
  } else {
    out(
      `尚未在本地发现完整的下游回执（run=${updated.task.runId || '无'}），继续保持待人工核对；` +
        `如已确认外部未发起调用，可执行：node "$CLI" queue reconcile --project ${projectId} --id ${taskId} --action withdraw`,
    );
  }
}

export async function cmdQueue(ctx: QueueCliContext, args: QueueCliArgs): Promise<void> {
  const sub = args.positional[1] ?? 'list';
  if (sub === 'draft') return await cmdQueueDraft(ctx, args);
  if (sub === 'submit') return await cmdQueueSubmit(ctx, args);
  if (sub === 'list') return cmdQueueList(ctx, args);
  if (sub === 'show') return cmdQueueShow(ctx, args);
  if (sub === 'withdraw') return await cmdQueueWithdraw(ctx, args);
  if (sub === 'enable') return await cmdQueueControl(ctx, args, 'enable');
  if (sub === 'disable') return await cmdQueueControl(ctx, args, 'disable');
  if (sub === 'pause') return await cmdQueueControl(ctx, args, 'pause');
  if (sub === 'resume') return await cmdQueueControl(ctx, args, 'resume');
  if (sub === 'claim') return await cmdQueueControl(ctx, args, 'claim');
  if (sub === 'mark-merged') return await cmdQueueMarkMerged(ctx, args);
  if (sub === 'update-base') return await cmdQueueUpdateBase(ctx, args);
  if (sub === 'reconcile') return await cmdQueueReconcile(ctx, args);
  ctx.fail(
    `未知子命令 queue ${sub}；可用：draft | submit | list | show | withdraw | enable | disable | pause | resume | claim | mark-merged | update-base | reconcile`,
  );
}
