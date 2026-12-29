// 长任务顺序队列（SH-03）持久化与跨进程协作锁存储层。
// 与既有单工单 manifest/events/decisions/inbox-archives 完全隔离，存储于 <homeRoot>/queue/。
import { crypto, fs, path, proc, setTimer } from './node.mts';
import {
  ID_RE,
  VERSION,
  digest,
  ensureDir,
  homeRoot,
  listDirNames,
  pidState,
  readJson,
  readText,
  removeFile,
  writeJson,
} from './store.mts';

export const QUEUE_SCHEMA_VERSION = 1;

export type QueueStatus =
  | 'DRAFT'
  | 'QUEUED'
  | 'BLOCKED'
  | 'CLAIMING'
  | 'RUNNING'
  | 'AWAITING_APPROVAL'
  | 'APPROVED'
  | 'COMPLETED'
  | 'FAILED'
  | 'BUDGET_PAUSED'
  | 'ABORTED'
  | 'REJECTED'
  | 'NEEDS_RECONCILE'
  | 'WITHDRAWN';

export type QueuePriority = 'high' | 'normal' | 'low';
export type DependencyRequire = 'MERGED' | 'COMPLETED';

export type DependencySpec = {
  taskId: string;
  require: DependencyRequire;
};

export type BudgetSpec = {
  maxTokens?: number | null;
  maxRuns?: number | null;
  costLimit?: string;
  note?: string;
  softLimitTokens?: number | null;
  reviewReserveTokens?: number | null;
  includeScheduling?: boolean;
};

export type BaseVersionSpec = {
  branch?: string;
  commit?: string;
};

export type MergeEvidence = {
  commitSha: string;
  branch: string;
  verifiedAt: string;
  note: string;
};

export type QueueControlState = {
  version: number;
  projectId: string;
  enabled: boolean;
  paused: boolean;
  pausedAt: string;
  pausedReason: string;
  claimOncePending: boolean;
  claimOnceRequestedAt: string;
  revision: number;
  updatedAt: string;
};

export type QueueTaskRecord = {
  version: number;
  taskId: string;
  submitKey: string;
  projectId: string;
  repoKey: string;
  title: string;
  goal: string;
  scope: string;
  dependsOn: DependencySpec[];
  priority: QueuePriority;
  deliverables: string;
  budget: BudgetSpec;
  baseVersion: BaseVersionSpec;
  specHash: string;
  status: QueueStatus;
  blockCode: string;
  blockReason: string;
  needsUserAction: boolean;
  userActionHint: string;
  enqueuedAt: string;
  claimToken: string;
  requestId: string;
  runId: string;
  claimedAt: string;
  dispatchedAt: string;
  dispatchConfirmed: boolean;
  baseCommitAtClaim: string;
  mergeEvidence: MergeEvidence | null;
  attemptSeq: number;
  createdAt: string;
  updatedAt: string;
  withdrawnAt: string;
  withdrawReason: string;
  revision: number;
};

export function normalizePriority(raw?: string): QueuePriority {
  const s = (raw ?? '').trim().toLowerCase();
  if (s === 'high') return 'high';
  if (s === 'low') return 'low';
  return 'normal';
}

export function normalizeRequire(raw?: string): DependencyRequire {
  return (raw ?? '').trim().toUpperCase() === 'COMPLETED' ? 'COMPLETED' : 'MERGED';
}

export function defaultQueueControlState(projectId: string): QueueControlState {
  return {
    version: QUEUE_SCHEMA_VERSION,
    projectId,
    enabled: false,
    paused: false,
    pausedAt: '',
    pausedReason: '',
    claimOncePending: false,
    claimOnceRequestedAt: '',
    revision: 0,
    updatedAt: '',
  };
}

// 与 Hub ExternalQueueStore.computeSpecHash 逐字节一致的规范化规格指纹。
export function computeQueueSpecHash(input: {
  projectId: string;
  repoKey: string;
  title: string;
  goal: string;
  scope: string;
  priority: QueuePriority;
  deliverables: string;
  dependsOn: DependencySpec[];
  budget: BudgetSpec;
  baseVersion: BaseVersionSpec;
}): string {
  const deps = [...(input.dependsOn ?? [])]
    .filter((d) => d && (d.taskId ?? '').trim() !== '')
    .sort((a, b) => (a.taskId.trim() < b.taskId.trim() ? -1 : a.taskId.trim() > b.taskId.trim() ? 1 : 0))
    .map((d) => `${d.taskId.trim()}:${normalizeRequire(d.require)}`)
    .join(',');
  const j = (v?: string): string => JSON.stringify((v ?? '').trim());
  const b = input.budget ?? {};
  const bv = input.baseVersion ?? {};
  const canonical = [
    'v1',
    `projectId=${j(input.projectId)}`,
    `repoKey=${j(input.repoKey)}`,
    `title=${j(input.title)}`,
    `goal=${j(input.goal)}`,
    `scope=${j(input.scope)}`,
    `priority=${j(normalizePriority(input.priority))}`,
    `deliverables=${j(input.deliverables)}`,
    `dependsOn=${deps}`,
    `budget.maxTokens=${b.maxTokens != null ? String(b.maxTokens) : ''}`,
    `budget.maxRuns=${b.maxRuns != null ? String(b.maxRuns) : ''}`,
    `budget.costLimit=${j(b.costLimit)}`,
    `budget.note=${j(b.note)}`,
    ...(b.softLimitTokens != null || b.reviewReserveTokens != null || b.includeScheduling === true
      ? [
          `budget.softLimitTokens=${b.softLimitTokens != null ? String(b.softLimitTokens) : ''}`,
          `budget.reviewReserveTokens=${b.reviewReserveTokens != null ? String(b.reviewReserveTokens) : ''}`,
          `budget.includeScheduling=${b.includeScheduling === true ? 'true' : 'false'}`,
        ]
      : []),
    `baseVersion.branch=${j(bv.branch)}`,
    `baseVersion.commit=${j(bv.commit)}`,
    '',
  ].join('\n');
  return digest(canonical);
}

export function queueRootDir(): string {
  return path.join(homeRoot(), 'queue');
}

export function queueControlFile(projectId: string): string {
  return path.join(queueRootDir(), 'state', `${projectId}.json`);
}

export function queueItemDir(projectId: string): string {
  return path.join(queueRootDir(), 'items', projectId);
}

export function queueItemFile(projectId: string, taskId: string): string {
  return path.join(queueItemDir(projectId), `${taskId}.json`);
}

export function queueLockFile(projectId: string): string {
  return path.join(queueRootDir(), 'locks', `${projectId}.op.lock`);
}

export function loadQueueControlState(projectId: string): QueueControlState {
  if (!ID_RE.test(projectId)) return defaultQueueControlState(projectId);
  const raw = readJson<Partial<QueueControlState>>(queueControlFile(projectId));
  if (!raw || raw.projectId !== projectId) return defaultQueueControlState(projectId);
  return {
    version: typeof raw.version === 'number' ? raw.version : QUEUE_SCHEMA_VERSION,
    projectId,
    enabled: raw.enabled === true,
    paused: raw.paused === true,
    pausedAt: typeof raw.pausedAt === 'string' ? raw.pausedAt : '',
    pausedReason: typeof raw.pausedReason === 'string' ? raw.pausedReason : '',
    claimOncePending: raw.claimOncePending === true,
    claimOnceRequestedAt: typeof raw.claimOnceRequestedAt === 'string' ? raw.claimOnceRequestedAt : '',
    revision: typeof raw.revision === 'number' && Number.isSafeInteger(raw.revision) ? raw.revision : 0,
    updatedAt: typeof raw.updatedAt === 'string' ? raw.updatedAt : '',
  };
}

export function saveQueueControlState(state: QueueControlState): void {
  writeJson(queueControlFile(state.projectId), state);
}

export function loadQueueTask(projectId: string, taskId: string): QueueTaskRecord | undefined {
  if (!ID_RE.test(projectId) || !ID_RE.test(taskId)) return undefined;
  const raw = readJson<QueueTaskRecord>(queueItemFile(projectId, taskId));
  if (!raw || raw.projectId !== projectId || raw.taskId !== taskId || typeof raw.status !== 'string') {
    return undefined;
  }
  return raw;
}

export function saveQueueTask(task: QueueTaskRecord): void {
  writeJson(queueItemFile(task.projectId, task.taskId), task);
}

export function listQueueTasks(projectId: string): QueueTaskRecord[] {
  if (!ID_RE.test(projectId)) return [];
  const dir = queueItemDir(projectId);
  const names = listDirNames(dir);
  const out: QueueTaskRecord[] = [];
  for (const name of names) {
    if (!name.endsWith('.json')) continue;
    const taskId = name.slice(0, -5);
    const task = loadQueueTask(projectId, taskId);
    if (task) out.push(task);
  }
  out.sort((a, b) => {
    const ea = a.enqueuedAt || '';
    const eb = b.enqueuedAt || '';
    if (ea !== eb) return ea < eb ? -1 : 1;
    if (a.createdAt !== b.createdAt) return a.createdAt < b.createdAt ? -1 : 1;
    return a.taskId < b.taskId ? -1 : a.taskId > b.taskId ? 1 : 0;
  });
  return out;
}

// 纯文件只读解析 Git 仓库当前 HEAD（不执行子进程、不改仓库、拒绝符号链接）。
export function readRepoGitHeadStatic(repoRoot: string): { commit: string; branch: string } | undefined {
  try {
    const dotGit = path.join(repoRoot, '.git');
    const st = fs.lstatSync(dotGit);
    if (st.isSymbolicLink()) return undefined;
    let gitDir = '';
    let commonDir = '';
    if (st.isDirectory()) {
      gitDir = fs.realpathSync(dotGit);
      commonDir = gitDir;
    } else if (st.isFile()) {
      const content = readText(dotGit, 4096);
      if (!content) return undefined;
      const trimmed = content.trim();
      if (!trimmed.startsWith('gitdir:')) return undefined;
      gitDir = fs.realpathSync(path.resolve(repoRoot, trimmed.slice('gitdir:'.length).trim()));
      const commonText = readText(path.join(gitDir, 'commondir'), 4096);
      commonDir = commonText ? fs.realpathSync(path.resolve(gitDir, commonText.trim())) : gitDir;
    } else {
      return undefined;
    }
    const headText = readText(path.join(gitDir, 'HEAD'), 512);
    if (!headText) return undefined;
    const head = headText.trim();
    if (head.startsWith('ref:')) {
      const refName = head.slice('ref:'.length).trim();
      if (refName.includes('..') || refName.startsWith('/') || refName.includes('\\')) return undefined;
      const branch = refName.startsWith('refs/heads/') ? refName.slice('refs/heads/'.length) : refName;
      for (const base of [gitDir, commonDir]) {
        const refText = readText(path.join(base, refName), 256);
        if (refText && /^[a-f0-9]{40,64}$/.test(refText.trim().toLowerCase())) {
          return { commit: refText.trim().toLowerCase(), branch };
        }
      }
      const packed = readText(path.join(commonDir, 'packed-refs'), 512 * 1024);
      if (packed) {
        for (const line of packed.split(/\r?\n/)) {
          const t = line.trim();
          if (!t || t.startsWith('#') || t.startsWith('^')) continue;
          const sp = t.indexOf(' ');
          if (sp > 0 && t.slice(sp + 1).trim() === refName) {
            const sha = t.slice(0, sp).trim().toLowerCase();
            if (/^[a-f0-9]{40,64}$/.test(sha)) return { commit: sha, branch };
          }
        }
      }
      return undefined;
    }
    const detached = head.toLowerCase();
    if (/^[a-f0-9]{40,64}$/.test(detached)) {
      return { commit: detached, branch: '' };
    }
    return undefined;
  } catch {
    return undefined;
  }
}

// ---------- 与 Hub ExternalQueueStore 共用的项目级跨进程协作锁 ----------

function sleepMs(ms: number): Promise<void> {
  return new Promise((resolve) => {
    setTimer(() => resolve(), ms);
  });
}

function tryCreateLockFile(file: string, token: string): boolean {
  let fd = -1;
  try {
    fd = fs.openSync(file, 'wx', 0o600);
    fs.writeSync(fd, token + '\n');
    fs.fsyncSync(fd);
    return true;
  } catch {
    return false;
  } finally {
    if (fd >= 0) {
      try {
        fs.closeSync(fd);
      } catch {
        // 忽略
      }
    }
  }
}

function releaseLockFile(file: string, token: string): void {
  const cur = readText(file, 128);
  if (cur !== undefined && cur.trim() === token) {
    removeFile(file);
  }
}

function parsePidPrefix(text: string): number {
  const trimmed = text.trim();
  const sep = trimmed.indexOf(':');
  const head = sep >= 0 ? trimmed.slice(0, sep) : trimmed;
  const pid = Number.parseInt(head.trim(), 10);
  return Number.isInteger(pid) && pid > 0 ? pid : -1;
}

function tryReclaimDeadQueueLock(lockFile: string, newToken: string): boolean {
  const guardFile = `${lockFile}.recover`;
  const guardToken = `${proc.pid}:${crypto.randomUUID()}`;
  if (!tryCreateLockFile(guardFile, guardToken)) return false;
  try {
    const existing = readText(lockFile, 128);
    if (existing === undefined || existing.trim() === '') return false;
    const pid = parsePidPrefix(existing);
    if (pid <= 0 || pid === proc.pid) return false;
    if (pidState(pid) !== 'dead') return false;
    const again = readText(lockFile, 128);
    if (again !== existing) return false;
    removeFile(lockFile);
    return tryCreateLockFile(lockFile, newToken);
  } finally {
    releaseLockFile(guardFile, guardToken);
  }
}

export async function withQueueLock<T>(
  projectId: string,
  fn: () => T | Promise<T>,
  waitMs = 1500,
): Promise<T> {
  const file = queueLockFile(projectId);
  ensureDir(path.dirname(file));
  const token = `${proc.pid}:${crypto.randomUUID()}`;
  const deadline = Date.now() + waitMs;
  let acquired = false;
  while (true) {
    if (tryCreateLockFile(file, token) || tryReclaimDeadQueueLock(file, token)) {
      acquired = true;
      break;
    }
    if (Date.now() >= deadline) break;
    await sleepMs(25);
  }
  if (!acquired) {
    throw new Error(`项目 ${projectId} 的队列锁正被另一进程占用（可能正在领取或提交），请稍后重试`);
  }
  try {
    return await fn();
  } finally {
    releaseLockFile(file, token);
  }
}

export const QUEUE_ACTIVE_STATUSES: ReadonlySet<QueueStatus> = new Set<QueueStatus>([
  'QUEUED',
  'BLOCKED',
  'CLAIMING',
  'RUNNING',
  'AWAITING_APPROVAL',
  'APPROVED',
  'COMPLETED',
  'NEEDS_RECONCILE',
]);

export const QUEUE_WITHDRAWABLE_STATUSES: ReadonlySet<QueueStatus> = new Set<QueueStatus>([
  'DRAFT',
  'QUEUED',
  'BLOCKED',
]);

export const QUEUE_DEFAULT_VERSION = VERSION;
