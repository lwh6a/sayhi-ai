// Hub 自主调度的本机小工具：可信提交、隔离 worktree、完整补丁与固定阶段提示。
// 不读取环境凭据，不接受 shell 命令；可执行文件只来自调用方显式传入的本机配置。
import {
  crypto,
  decodeUtf8Strict,
  fs,
  loadSqlite,
  os,
  path,
  proc,
  setTimer,
  spawn,
  utf8Bytes,
  type Child,
  type SqliteDatabase,
} from './node.mts';
import {
  ID_RE,
  MAX_ARTIFACT_BYTES,
  STAGE_NAMES,
  UUID_RE,
  VERSION,
  artifactPath,
  canonical,
  ensureDir,
  hasSecret,
  homeRoot,
  inside,
  latestArtifact,
  listDecisions,
  listEvents,
  listRuns,
  loadManifest,
  pidState,
  readText,
  removeFile,
  runDir,
  scrub,
  writeJson,
  type EventRecord,
  type Manifest,
  type ProjectRecord,
  type Tokens,
} from './store.mts';
import { decodeAgyErrorDetailsProtobuf, isStrictLowerUuid } from './agy-design-denial-evidence.mts';

export type AutonomyRequest = {
  version: number;
  projectId: string;
  runId: string;
  confirmRetry: boolean;
  pauseId?: string;
  retryStage?: string;
  expectedAttemptNo?: number;
  expectedAttemptId?: string;
  idempotencyKey?: string;
  createdAt: string;
};

export type AutonomyStateSummary = {
  status: string;
  pauseId: string;
  pausedAt: string;
  launchAction: string;
  reasonCode: string;
};

export type AutonomyStateDetail = AutonomyStateSummary & {
  currentStage: string;
  route: string;
  waitingOn: string;
  confirmRetry: boolean;
  retryStage: string;
  lastConsumedPauseId: string;
  launchInFlight: boolean;
  launchStage: string;
  launchAttemptId: string;
  launchPid: number;
  launchProcessStartedAt: string;
  launchExited: boolean;
  lastRequestCreatedAt: string;
  reviewQuotaResetAt: string;
  designReadDeniedRetries: number;
  designReadDeniedAttemptId: string;
  designReadDeniedTools: string;
  designReadDeniedRecheckPending: boolean;
  designReadDeniedRecheckStatus: string;
  designReadDeniedRecheckAttemptId: string;
  designReadDeniedRecheckTargetAttemptId: string;
  designReadDeniedSessionId: string;
};

export type NativeAgySessionProbe = {
  checked: boolean;
  found: boolean;
  stepCount: number;
  lastStepStatus: number | null;
  detectedCategory: 'QUOTA_EXHAUSTED' | 'AUTH_ERROR' | 'REJECTED' | 'DISPATCHED_NO_TERMINAL' | '';
  quotaResetAt: string;
  safeHint: string;
};

export type WorktreeRecord = {
  version: number;
  projectId: string;
  runId: string;
  baseRevision: string;
  workspacePaths?: string[];
  cwd: string;
  gitDir: string;
  commonDir: string;
  projectRoot: string;
  baselineSensitive: Record<string, string>;
  baselineSensitiveDirs: string[];
  baselineSymlinks: Record<string, string>;
  createdAt: string;
};

export type RevisionBlocker = {
  blockerKey: string;
  origin: 'NEW' | 'LEGACY';
  filePath: string;
  text: string;
};

export type RevisionHandoff = {
  version: number;
  projectId: string;
  runId: string;
  round: number;
  baseline: string;
  previousPatchSha256: string;
  previousReviewSha256: string;
  blockers: RevisionBlocker[];
  affectedFiles: string[];
  diffFiles: string[];
  handoffDigest: string;
  createdAt: string;
};

type ProcessResult = { code: number | null; stdout: string; overflow: boolean };

type WorktreeAudit = {
  sensitiveFiles: Record<string, string>;
  sensitiveDirs: string[];
  symlinks: Record<string, string>;
};

const NULL_DEV = path.sep === '\\' ? 'NUL' : '/dev/null';
const MAX_SENSITIVE_FILE_BYTES = MAX_ARTIFACT_BYTES;
const MAX_AUDIT_ENTRIES = 100_000;
const MAX_AUDIT_DEPTH = 64;

const SENSITIVE_DIRS = new Set([
  '.git',
  '.claude',
  '.gemini',
  '.agy',
  '.antigravity',
  '.codex',
  '.agents',
  '.vscode',
  '.cursor',
  '.windsurf',
  '.githooks',
  '.husky',
]);

const SENSITIVE_FILES = new Set([
  '.gitattributes',
  '.gitmodules',
  '.gitconfig',
  '.mcp.json',
  '.claude.json',
  '.envrc',
]);

const SAFE_GIT_CONFIG_ARGS: readonly string[] = [
  '-c',
  `core.hooksPath=${NULL_DEV}`,
  '-c',
  'core.fsmonitor=false',
  '-c',
  'core.untrackedCache=false',
  '-c',
  `core.attributesFile=${NULL_DEV}`,
  '-c',
  'core.sshCommand=false',
  '-c',
  'core.pager=cat',
  '-c',
  'diff.external=',
  '-c',
  'submodule.recurse=false',
  '-c',
  'protocol.ext.allow=never',
  '-c',
  'credential.helper=',
  '-c',
  'gc.auto=0',
];

function safeGitEnv(extra?: Record<string, string>): Record<string, string | undefined> {
  const env: Record<string, string | undefined> = {};
  for (const [k, v] of Object.entries(proc.env)) {
    if (v === undefined || /^git_/i.test(k)) continue;
    env[k] = v;
  }
  env.GIT_TERMINAL_PROMPT = '0';
  env.GIT_CONFIG_NOSYSTEM = '1';
  env.GIT_CONFIG_GLOBAL = NULL_DEV;
  env.GIT_ATTR_NOSYSTEM = '1';
  if (extra) {
    for (const [k, v] of Object.entries(extra)) env[k] = v;
  }
  return env;
}

function processText(
  bin: string,
  args: string[],
  input = '',
  maxBytes = MAX_ARTIFACT_BYTES,
  env?: Record<string, string | undefined>,
): Promise<ProcessResult> {
  return new Promise((resolve) => {
    let child: Child;
    try {
      child = spawn(bin, args, { stdio: ['pipe', 'pipe', 'pipe'], shell: false, ...(env ? { env } : {}) });
    } catch {
      resolve({ code: null, stdout: '', overflow: false });
      return;
    }
    let stdout = '';
    let overflow = false;
    let settled = false;
    const finish = (code: number | null): void => {
      if (settled) return;
      settled = true;
      resolve({ code, stdout, overflow });
    };
    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (chunk: string) => {
      if (overflow) return;
      stdout += chunk;
      if (utf8Bytes(stdout) > maxBytes) {
        overflow = true;
        stdout = '';
        try {
          child.kill();
        } catch {
          // 忽略
        }
      }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', () => {
      // 错误正文可能含环境信息，只消费、不展示、不落盘。
    });
    child.on('error', () => finish(null));
    child.on('close', (code: number | null) => finish(code));
    child.stdin.on('error', () => {
      // 进程提前退出时由 close 给出失败。
    });
    try {
      if (input) child.stdin.write(input);
      child.stdin.end();
    } catch {
      // 同上
    }
  });
}

function ensureGitBin(bin: string): void {
  if (!path.isAbsolute(bin)) throw new Error('git 可执行文件配置无效');
  try {
    if (!fs.statSync(bin).isFile()) throw new Error('git 可执行文件配置无效');
  } catch {
    throw new Error('git 可执行文件配置无效');
  }
}

async function gitRepo(
  bin: string,
  repoRoot: string,
  args: string[],
  input = '',
  maxBytes = 4096,
): Promise<ProcessResult> {
  ensureGitBin(bin);
  const result = await processText(
    bin,
    ['-C', repoRoot, ...SAFE_GIT_CONFIG_ARGS, ...args],
    input,
    maxBytes,
    safeGitEnv(),
  );
  if (result.code !== 0 || result.overflow) throw new Error('原仓库 Git 操作失败');
  return result;
}

async function gitWorktreeRaw(
  bin: string,
  record: WorktreeRecord,
  args: string[],
  input = '',
  maxBytes = 4096,
  indexFile?: string,
): Promise<ProcessResult> {
  ensureGitBin(bin);
  const extraEnv: Record<string, string> = {
    GIT_DIR: record.gitDir,
    GIT_WORK_TREE: record.cwd,
  };
  if (indexFile) extraEnv.GIT_INDEX_FILE = indexFile;
  return processText(
    bin,
    ['-C', record.cwd, `--git-dir=${record.gitDir}`, `--work-tree=${record.cwd}`, ...SAFE_GIT_CONFIG_ARGS, ...args],
    input,
    maxBytes,
    safeGitEnv(extraEnv),
  );
}

async function gitWorktree(
  bin: string,
  record: WorktreeRecord,
  args: string[],
  input = '',
  maxBytes = 4096,
  indexFile?: string,
): Promise<ProcessResult> {
  const result = await gitWorktreeRaw(bin, record, args, input, maxBytes, indexFile);
  if (result.code !== 0 || result.overflow) throw new Error('隔离副本 Git 操作失败');
  return result;
}

export function autonomyRequestFile(projectId: string, runId: string): string {
  return path.join(homeRoot(), 'autonomy', 'requests', projectId, `${runId}.json`);
}

export function autonomyStateFile(projectId: string, runId: string): string {
  return path.join(homeRoot(), 'autonomy', 'state', projectId, `${runId}.json`);
}

export function loadAutonomyState(projectId: string, runId: string): AutonomyStateSummary | undefined {
  const detail = loadAutonomyStateDetail(projectId, runId);
  if (!detail) return undefined;
  return {
    status: detail.status,
    pauseId: detail.pauseId,
    pausedAt: detail.pausedAt,
    launchAction: detail.launchAction,
    reasonCode: detail.reasonCode,
  };
}

export function loadAutonomyStateDetail(projectId: string, runId: string): AutonomyStateDetail | undefined {
  const text = readText(autonomyStateFile(projectId, runId), 131072);
  if (!text) return undefined;
  try {
    const parsed: unknown = JSON.parse(text);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return undefined;
    const v = parsed as Record<string, unknown>;
    if (v.projectId !== projectId || v.runId !== runId) return undefined;
    if (v.launch !== undefined && v.launch !== null && (typeof v.launch !== 'object' || Array.isArray(v.launch))) {
      return undefined;
    }
    const launch = v.launch ? (v.launch as Record<string, unknown>) : {};
    if (launch.action !== undefined && launch.action !== null && typeof launch.action !== 'string') return undefined;
    if (
      launch.pid !== undefined &&
      launch.pid !== null &&
      (typeof launch.pid !== 'number' || !Number.isSafeInteger(launch.pid) || launch.pid < 0)
    ) {
      return undefined;
    }
    if (v.confirmRetry !== undefined && v.confirmRetry !== null && typeof v.confirmRetry !== 'boolean') {
      return undefined;
    }
    if (v.retryStage !== undefined && v.retryStage !== null && typeof v.retryStage !== 'string') return undefined;
    if (
      v.designReadDeniedAttemptId !== undefined &&
      v.designReadDeniedAttemptId !== null &&
      typeof v.designReadDeniedAttemptId !== 'string'
    ) {
      return undefined;
    }
    if (
      v.designReadDeniedSessionId !== undefined &&
      v.designReadDeniedSessionId !== null &&
      typeof v.designReadDeniedSessionId !== 'string'
    ) {
      return undefined;
    }
    if (
      v.designReadDeniedTools !== undefined &&
      v.designReadDeniedTools !== null &&
      typeof v.designReadDeniedTools !== 'string'
    ) {
      return undefined;
    }
    if (
      v.designReadDeniedRecheckPending !== undefined &&
      v.designReadDeniedRecheckPending !== null &&
      typeof v.designReadDeniedRecheckPending !== 'boolean'
    ) {
      return undefined;
    }
    if (
      v.designReadDeniedRecheckTargetAttemptId !== undefined &&
      v.designReadDeniedRecheckTargetAttemptId !== null &&
      typeof v.designReadDeniedRecheckTargetAttemptId !== 'string'
    ) {
      return undefined;
    }
    if (
      v.designReadDeniedRecheck !== undefined &&
      v.designReadDeniedRecheck !== null &&
      (typeof v.designReadDeniedRecheck !== 'object' || Array.isArray(v.designReadDeniedRecheck))
    ) {
      return undefined;
    }
    const recheck = v.designReadDeniedRecheck ? (v.designReadDeniedRecheck as Record<string, unknown>) : undefined;
    const hasRecheck = Boolean(recheck && Object.keys(recheck).length > 0);
    const designReadDeniedRecheckStatus = hasRecheck
      ? typeof recheck?.status === 'string' && recheck.status !== ''
        ? recheck.status
        : 'invalid'
      : '';
    const designReadDeniedRecheckAttemptId =
      hasRecheck && typeof recheck?.attemptId === 'string' ? recheck.attemptId : '';
    const retriesRaw = v.designReadDeniedRetries;
    let designReadDeniedRetries = 0;
    if (retriesRaw !== undefined) {
      if (typeof retriesRaw !== 'number' || !Number.isSafeInteger(retriesRaw) || retriesRaw < 0) return undefined;
      designReadDeniedRetries = retriesRaw;
    }
    const launchAction = typeof launch.action === 'string' ? launch.action : '';
    const launchPid = typeof launch.pid === 'number' && Number.isSafeInteger(launch.pid) ? launch.pid : 0;
    const launchInFlight = launchAction !== '' || (launchPid > 0 && launch.exited !== true);
    return {
      status: typeof v.status === 'string' ? v.status : '',
      pauseId: typeof v.pauseId === 'string' ? v.pauseId : '',
      pausedAt: typeof v.pausedAt === 'string' ? v.pausedAt : '',
      launchAction,
      reasonCode: typeof v.reasonCode === 'string' ? v.reasonCode : '',
      designReadDeniedRecheckPending: v.designReadDeniedRecheckPending === true,
      currentStage: typeof v.currentStage === 'string' ? v.currentStage : '',
      route: typeof v.route === 'string' ? v.route : '',
      waitingOn: typeof v.waitingOn === 'string' ? v.waitingOn : '',
      confirmRetry: v.confirmRetry === true,
      retryStage: typeof v.retryStage === 'string' ? v.retryStage : '',
      lastConsumedPauseId: typeof v.lastConsumedPauseId === 'string' ? v.lastConsumedPauseId : '',
      launchInFlight,
      launchStage: typeof launch.stage === 'string' ? launch.stage : '',
      launchAttemptId: typeof launch.attemptId === 'string' ? launch.attemptId : '',
      launchPid,
      launchProcessStartedAt: typeof launch.processStartedAt === 'string' ? launch.processStartedAt : '',
      launchExited: launch.exited === true,
      lastRequestCreatedAt: typeof v.lastRequestCreatedAt === 'string' ? v.lastRequestCreatedAt : '',
      reviewQuotaResetAt: typeof v.reviewQuotaResetAt === 'string' ? v.reviewQuotaResetAt : '',
      designReadDeniedRetries,
      designReadDeniedAttemptId: typeof v.designReadDeniedAttemptId === 'string' ? v.designReadDeniedAttemptId : '',
      designReadDeniedTools: typeof v.designReadDeniedTools === 'string' ? v.designReadDeniedTools : '',
      designReadDeniedRecheckStatus,
      designReadDeniedRecheckAttemptId,
      designReadDeniedRecheckTargetAttemptId:
        typeof v.designReadDeniedRecheckTargetAttemptId === 'string' ? v.designReadDeniedRecheckTargetAttemptId : '',
      designReadDeniedSessionId: typeof v.designReadDeniedSessionId === 'string' ? v.designReadDeniedSessionId : '',
    };
  } catch {
    return undefined;
  }
}

export function loadAutonomyRequest(projectId: string, runId: string): AutonomyRequest | undefined {
  const text = readText(autonomyRequestFile(projectId, runId), 16384);
  if (!text) return undefined;
  try {
    const parsed: unknown = JSON.parse(text);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return undefined;
    const v = parsed as Record<string, unknown>;
    if (v.projectId !== projectId || v.runId !== runId || typeof v.createdAt !== 'string') return undefined;
    return {
      version: typeof v.version === 'number' ? v.version : VERSION,
      projectId,
      runId,
      confirmRetry: v.confirmRetry === true,
      ...(typeof v.pauseId === 'string' && v.pauseId ? { pauseId: v.pauseId } : {}),
      createdAt: v.createdAt,
    };
  } catch {
    return undefined;
  }
}

export function submitAutonomy(
  projectId: string,
  runId: string,
  confirmRetry: boolean,
  pauseId = '',
  afterIso = '',
  extra?: {
    retryStage?: string;
    expectedAttemptNo?: number;
    expectedAttemptId?: string;
    idempotencyKey?: string;
  },
): void {
  let nowMs = Date.now();
  if (afterIso) {
    const afterMs = Date.parse(afterIso);
    if (Number.isFinite(afterMs) && nowMs <= afterMs) nowMs = afterMs + 1;
  }
  const request: AutonomyRequest = {
    version: VERSION,
    projectId,
    runId,
    confirmRetry,
    ...(pauseId ? { pauseId } : {}),
    ...(extra?.retryStage ? { retryStage: extra.retryStage } : {}),
    ...(extra?.expectedAttemptNo !== undefined ? { expectedAttemptNo: extra.expectedAttemptNo } : {}),
    ...(extra?.expectedAttemptId ? { expectedAttemptId: extra.expectedAttemptId } : {}),
    ...(extra?.idempotencyKey ? { idempotencyKey: extra.idempotencyKey } : {}),
    createdAt: new Date(nowMs).toISOString(),
  };
  writeJson(autonomyRequestFile(projectId, runId), request);
}

const NATIVE_PROBE_QUOTA_RE =
  /\b(?:quota[_\s-]?exceeded|insufficient[_\s-]?quota|usage[_\s-]?limit[_\s-]?(?:reached|exceeded)|5[- ]?hour\s+(?:third[- ]?party\s+)?usage\s+(?:limit|quota)|rate[_\s-]?limit[_\s-]?exceeded|resource[_\s-]?exhausted)\b/i;
const NATIVE_PROBE_AUTH_RE =
  /\b(?:authentication[_\s-]?error|unauthenticated|unauthorized|invalid[_\s-]?api[_\s-]?key|not\s+logged\s+in|login\s+required|token\s+expired|session\s+expired)\b/i;
const NATIVE_PROBE_REJECT_RE =
  /\b(?:permission[_\s-]?denied|policy[_\s-]?violation|content[_\s-]?policy|matches\s+user-configured\s+deny\s+rule)\b/i;
const NATIVE_PROBE_RESET_RE =
  /(?:will\s+reset\s+at|reset(?:s)?\s+at|available\s+again\s+at)\s+(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?: ?(?:Z|[+-]\d{2}:?\d{2}))?(?: [A-Za-z0-9_+.-]{1,16})?)/i;

/**
 * 严格只读探测本机 Antigravity 0600 原生会话库元数据（trajectory_meta / steps），
 * 不读取任何会话正文、提示词或模型回复，不写库，不泄露本机绝对路径。
 * 绝不凭原生数据库直接伪造 TERMINAL_SUCCESS；仅用于核查会话是否存在及是否记录了明确错误元数据。
 */
export async function probeAgyNativeSessionReadOnly(sessionId: string): Promise<NativeAgySessionProbe> {
  if (!isStrictLowerUuid(sessionId)) {
    return {
      checked: false,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: '',
      quotaResetAt: '',
      safeHint: '无标准原生 UUID 会话标识，无法回查本机原生会话元数据',
    };
  }
  if (typeof proc.getuid !== 'function') {
    return {
      checked: false,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: '',
      quotaResetAt: '',
      safeHint: '当前运行环境不支持安全核验本机原生会话库属主',
    };
  }
  const myUid = proc.getuid();
  const rawHome = os.homedir();
  const realHome = rawHome && path.isAbsolute(rawHome) ? canonical(rawHome) : undefined;
  if (!realHome) {
    return {
      checked: false,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: '',
      quotaResetAt: '',
      safeHint: '无法定位受信任本机原生会话目录',
    };
  }
  let dirCursor = realHome;
  for (const part of ['.gemini', 'antigravity-cli', 'conversations']) {
    dirCursor = path.join(dirCursor, part);
    const st = lstatOrNull(dirCursor);
    if (!st || st.isSymbolicLink() || !st.isDirectory() || st.uid !== myUid) {
      return {
        checked: true,
        found: false,
        stepCount: 0,
        lastStepStatus: null,
        detectedCategory: 'DISPATCHED_NO_TERMINAL',
        quotaResetAt: '',
        safeHint: '本机未找到受信任的 Antigravity 原生会话目录',
      };
    }
  }
  const dbPath = path.join(dirCursor, `${sessionId}.db`);
  const dbStat = lstatOrNull(dbPath);
  if (!dbStat || dbStat.isSymbolicLink() || !dbStat.isFile() || dbStat.uid !== myUid || (dbStat.mode & 0o7777) !== 0o600 || dbStat.size <= 0) {
    return {
      checked: true,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: 'DISPATCHED_NO_TERMINAL',
      quotaResetAt: '',
      safeHint: '本机未找到对应原生会话文件或权限不符合 0600，按未见终态保守暂停',
    };
  }
  const realDb = canonical(dbPath);
  if (!realDb || realDb !== dbPath || !inside(realHome, realDb)) {
    return {
      checked: true,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: 'DISPATCHED_NO_TERMINAL',
      quotaResetAt: '',
      safeHint: '原生会话文件真实路径核验未通过',
    };
  }
  const sqlite = await loadSqlite();
  if (!sqlite) {
    return {
      checked: false,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: '',
      quotaResetAt: '',
      safeHint: '当前 Node 运行时缺少内置 node:sqlite，无法只读核查原生会话库',
    };
  }
  let db: SqliteDatabase | undefined;
  try {
    db = new sqlite.DatabaseSync(realDb, { readOnly: true });
    const metaRows = db.prepare('SELECT cascade_id FROM trajectory_meta LIMIT 2').all();
    if (metaRows.length !== 1 || metaRows[0]?.cascade_id !== sessionId) {
      return {
        checked: true,
        found: false,
        stepCount: 0,
        lastStepStatus: null,
        detectedCategory: 'DISPATCHED_NO_TERMINAL',
        quotaResetAt: '',
        safeHint: '原生会话元数据 cascade_id 与当前记录不匹配',
      };
    }
    const stepRows = db.prepare('SELECT idx, step_type, status, error_details FROM steps ORDER BY idx ASC LIMIT 200').all();
    const stepCount = stepRows.length;
    const lastRow = stepCount > 0 ? stepRows[stepCount - 1] : undefined;
    const lastStepStatus = typeof lastRow?.status === 'number' ? lastRow.status : null;
    let detectedCategory: NativeAgySessionProbe['detectedCategory'] = 'DISPATCHED_NO_TERMINAL';
    let quotaResetAt = '';
    let safeHint =
      stepCount > 0
        ? `已只读回查原生会话元数据（共 ${stepCount} 步），未形成受信任 CLI 终态产物，继续保守暂停`
        : '原生会话已建立但尚无步骤记录，未见有效终态';
    for (let i = stepRows.length - 1; i >= 0; i -= 1) {
      const blob = stepRows[i]?.error_details;
      if (!(blob instanceof Uint8Array) || blob.byteLength === 0 || blob.byteLength > 65536) continue;
      const decoded = decodeAgyErrorDetailsProtobuf(blob) ?? decodeUtf8Strict(blob) ?? '';
      if (!decoded) continue;
      const clean = scrub(decoded);
      const resetMatch = NATIVE_PROBE_RESET_RE.exec(clean);
      if (resetMatch && !quotaResetAt) quotaResetAt = resetMatch[1]!.trim().slice(0, 64);
      if (NATIVE_PROBE_QUOTA_RE.test(clean)) {
        detectedCategory = 'QUOTA_EXHAUSTED';
        safeHint = quotaResetAt
          ? `原生会话元数据记录额度受限（已知恢复时间：${quotaResetAt}）`
          : '原生会话元数据记录额度受限';
        break;
      }
      if (NATIVE_PROBE_AUTH_RE.test(clean)) {
        detectedCategory = 'AUTH_ERROR';
        safeHint = '原生会话元数据记录登录或鉴权异常';
        break;
      }
      if (NATIVE_PROBE_REJECT_RE.test(clean)) {
        detectedCategory = 'REJECTED';
        safeHint = '原生会话元数据记录权限或策略拒绝';
        break;
      }
    }
    return {
      checked: true,
      found: true,
      stepCount,
      lastStepStatus,
      detectedCategory,
      quotaResetAt,
      safeHint,
    };
  } catch {
    return {
      checked: true,
      found: false,
      stepCount: 0,
      lastStepStatus: null,
      detectedCategory: 'DISPATCHED_NO_TERMINAL',
      quotaResetAt: '',
      safeHint: '只读核查原生会话库元数据失败，按未见终态保守暂停',
    };
  } finally {
    if (db) {
      try {
        db.close();
      } catch {
        // 忽略关闭异常
      }
    }
  }
}

function worktreeFile(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'autonomy-worktree.json');
}

export function revisionHandoffFile(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'autonomy-revision-handoff.json');
}

export function computeRevisionHandoffDigest(h: {
  projectId: string;
  runId: string;
  round: number;
  baseline: string;
  previousPatchSha256: string;
  previousReviewSha256: string;
  blockers: RevisionBlocker[];
  affectedFiles: string[];
  diffFiles: string[];
}): string {
  const lines = [
    'revision-handoff-v1',
    h.projectId,
    h.runId,
    String(h.round),
    h.baseline,
    h.previousPatchSha256,
    h.previousReviewSha256,
    `affected:${h.affectedFiles.join(',')}`,
    `diff:${h.diffFiles.join(',')}`,
    ...h.blockers.map((b) => `blocker:${b.origin}|${b.blockerKey}|${b.filePath}|${b.text}`),
  ];
  return crypto.createHash('sha256').update(lines.join('\n'), 'utf8').digest('hex');
}

export function loadAndVerifyRevisionHandoff(
  projectId: string,
  runId: string,
  expectedRound: number,
  expectedBaseline: string,
  expectedPrevPatchSha: string,
): { ok: true; handoff: RevisionHandoff } | { ok: false; reason: string } {
  const text = readText(revisionHandoffFile(projectId, runId), 262144);
  if (!text) return { ok: false, reason: '缺少修订退回交接文件（autonomy-revision-handoff.json）' };
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return { ok: false, reason: '修订退回交接文件 JSON 损坏' };
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { ok: false, reason: '修订退回交接文件结构非法' };
  }
  const v = parsed as Record<string, unknown>;
  if (v.version !== VERSION || v.projectId !== projectId || v.runId !== runId) {
    return { ok: false, reason: '修订退回交接归属的项目或工单号与当前运行不匹配' };
  }
  if (typeof v.round !== 'number' || !Number.isSafeInteger(v.round) || v.round !== expectedRound || v.round < 2) {
    return { ok: false, reason: `修订退回交接轮次（${String(v.round)}）与期望第 ${expectedRound} 轮不匹配` };
  }
  if (typeof v.baseline !== 'string' || !v.baseline || v.baseline !== expectedBaseline) {
    return { ok: false, reason: '修订退回交接基线与隔离副本 baseRevision 不一致' };
  }
  if (
    typeof v.previousPatchSha256 !== 'string' ||
    !/^[a-f0-9]{64}$/.test(v.previousPatchSha256) ||
    v.previousPatchSha256 !== expectedPrevPatchSha
  ) {
    return { ok: false, reason: '修订退回交接引用的上一版补丁摘要与当前最新补丁不一致' };
  }
  const previousReviewSha256 = typeof v.previousReviewSha256 === 'string' ? v.previousReviewSha256 : '';
  if (previousReviewSha256 && !/^[a-f0-9]{64}$/.test(previousReviewSha256)) {
    return { ok: false, reason: '修订退回交接引用的复核摘要格式非法' };
  }
  if (!Array.isArray(v.blockers) || v.blockers.length === 0) {
    return { ok: false, reason: '修订退回交接缺少确切阻断项' };
  }
  const blockers: RevisionBlocker[] = [];
  for (const raw of v.blockers) {
    if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
      return { ok: false, reason: '修订退回交接阻断项格式非法' };
    }
    const b = raw as Record<string, unknown>;
    const origin = b.origin === 'LEGACY' ? 'LEGACY' : b.origin === 'NEW' ? 'NEW' : '';
    if (!origin || typeof b.blockerKey !== 'string' || !b.blockerKey || typeof b.text !== 'string' || !b.text.trim()) {
      return { ok: false, reason: '修订退回交接阻断项缺少必要字段（origin/blockerKey/text）' };
    }
    blockers.push({
      blockerKey: b.blockerKey,
      origin,
      filePath: typeof b.filePath === 'string' ? b.filePath : '',
      text: b.text,
    });
  }
  if (!isStringArray(v.affectedFiles) || !isStringArray(v.diffFiles)) {
    return { ok: false, reason: '修订退回交接缺少合法的受影响文件列表' };
  }
  const expectedDigest = computeRevisionHandoffDigest({
    projectId,
    runId,
    round: v.round,
    baseline: v.baseline,
    previousPatchSha256: v.previousPatchSha256,
    previousReviewSha256,
    blockers,
    affectedFiles: v.affectedFiles,
    diffFiles: v.diffFiles,
  });
  if (typeof v.handoffDigest !== 'string' || v.handoffDigest !== expectedDigest) {
    return { ok: false, reason: '修订退回交接摘要（handoffDigest）校验不匹配' };
  }
  return {
    ok: true,
    handoff: {
      version: VERSION,
      projectId,
      runId,
      round: v.round,
      baseline: v.baseline,
      previousPatchSha256: v.previousPatchSha256,
      previousReviewSha256,
      blockers,
      affectedFiles: v.affectedFiles,
      diffFiles: v.diffFiles,
      handoffDigest: v.handoffDigest,
      createdAt: typeof v.createdAt === 'string' ? v.createdAt : '',
    },
  };
}

function isStringRecord(v: unknown): v is Record<string, string> {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return false;
  for (const val of Object.values(v as Record<string, unknown>)) {
    if (typeof val !== 'string') return false;
  }
  return true;
}

function isStringArray(v: unknown): v is string[] {
  return Array.isArray(v) && v.every((x) => typeof x === 'string');
}

export function loadWorktree(projectId: string, runId: string): WorktreeRecord | undefined {
  const text = readText(worktreeFile(projectId, runId), 262144);
  if (!text) return undefined;
  try {
    const value = JSON.parse(text) as WorktreeRecord;
    if (
      value.version !== VERSION ||
      value.projectId !== projectId ||
      value.runId !== runId ||
      !/^[a-f0-9]{40,64}$/.test(value.baseRevision) ||
      typeof value.cwd !== 'string' ||
      !path.isAbsolute(value.cwd) ||
      typeof value.gitDir !== 'string' ||
      !path.isAbsolute(value.gitDir) ||
      typeof value.commonDir !== 'string' ||
      !path.isAbsolute(value.commonDir) ||
      typeof value.projectRoot !== 'string' ||
      !path.isAbsolute(value.projectRoot) ||
      !isStringRecord(value.baselineSensitive) ||
      !isStringArray(value.baselineSensitiveDirs) ||
      !isStringRecord(value.baselineSymlinks)
    ) {
      return undefined;
    }
    if (value.workspacePaths !== undefined && !isStringArray(value.workspacePaths)) {
      delete value.workspacePaths;
    }
    return value;
  } catch {
    return undefined;
  }
}

function worktreeRootDir(): string {
  const dir = path.join(homeRoot(), 'worktrees');
  return canonical(dir) ?? path.join(canonical(homeRoot()) ?? homeRoot(), 'worktrees');
}

function lstatOrNull(p: string): ReturnType<typeof fs.lstatSync> | undefined {
  try {
    return fs.lstatSync(p);
  } catch {
    return undefined;
  }
}

function readPlainSmallFile(p: string, maxBytes = 4096): string {
  const st = lstatOrNull(p);
  if (!st || st.isSymbolicLink() || !st.isFile() || st.size > maxBytes) {
    throw new Error(`受检元数据文件异常：${path.basename(p)}`);
  }
  const text = fs.readFileSync(p, 'utf8');
  if (text.includes('\0')) throw new Error(`受检元数据文件包含非法字节：${path.basename(p)}`);
  return text;
}

function parseGitdirPointer(content: string, baseDir: string): string {
  const normalized = content.replace(/\r?\n$/, '');
  if (!normalized.startsWith('gitdir: ') || normalized.includes('\n') || normalized.includes('\r')) {
    throw new Error('工作区 .git 文件内容被修改或格式异常');
  }
  const target = normalized.slice('gitdir: '.length).trim();
  if (!target) throw new Error('工作区 .git 指向为空');
  const resolved = canonical(path.resolve(baseDir, target));
  if (!resolved) throw new Error('工作区 .git 指向不可解析');
  return resolved;
}

function resolveRepoCommonDirStatic(projectRoot: string): string {
  const dotGit = path.join(projectRoot, '.git');
  const st = lstatOrNull(dotGit);
  if (!st || st.isSymbolicLink()) throw new Error('原仓库 .git 不可信或为符号链接');
  if (st.isDirectory()) {
    const real = canonical(dotGit);
    if (!real) throw new Error('原仓库 .git 目录不可解析');
    return real;
  }
  if (st.isFile()) {
    const repoGitDir = parseGitdirPointer(readPlainSmallFile(dotGit), projectRoot);
    const commonFile = path.join(repoGitDir, 'commondir');
    const commonSt = lstatOrNull(commonFile);
    if (commonSt && !commonSt.isSymbolicLink() && commonSt.isFile()) {
      const commonRel = readPlainSmallFile(commonFile).trim();
      const commonReal = canonical(path.resolve(repoGitDir, commonRel));
      if (!commonReal) throw new Error('原仓库 commondir 不可解析');
      return commonReal;
    }
    return repoGitDir;
  }
  throw new Error('原仓库 .git 类型无效');
}

function isSensitiveDirPath(rel: string): boolean {
  const parts = rel.split('/').map((s) => s.toLowerCase());
  return parts.some((seg) => SENSITIVE_DIRS.has(seg));
}

function isSensitiveFilePath(rel: string): boolean {
  const parts = rel.split('/').map((s) => s.toLowerCase());
  if (parts.some((seg) => SENSITIVE_DIRS.has(seg))) return true;
  const base = parts[parts.length - 1] ?? '';
  return SENSITIVE_FILES.has(base);
}

function hashFileBytes(filePath: string, size: number): string {
  if (size > MAX_SENSITIVE_FILE_BYTES) throw new Error('隔离副本存在超大敏感配置文件，保留现场并暂停');
  const buf = fs.readFileSync(filePath);
  return crypto.createHash('sha256').update(buf).digest('hex');
}

function scanWorktreeTree(cwd: string): WorktreeAudit {
  const sensitiveFiles: Record<string, string> = {};
  const sensitiveDirs: string[] = [];
  const symlinks: Record<string, string> = {};
  let visited = 0;

  const walk = (absDir: string, relDir: string, depth: number): void => {
    if (depth > MAX_AUDIT_DEPTH) throw new Error('隔离副本目录层级过深，保留现场并暂停');
    const names = fs.readdirSync(absDir).sort();
    for (const name of names) {
      visited += 1;
      if (visited > MAX_AUDIT_ENTRIES) throw new Error('隔离副本文件数超过安全核验上限，保留现场并暂停');
      const full = path.join(absDir, name);
      const rel = relDir ? `${relDir}/${name}` : name;
      const st = lstatOrNull(full);
      if (!st) throw new Error(`隔离副本条目不可读：${rel}`);
      if (rel === '.git') continue;
      if (st.isSymbolicLink()) {
        symlinks[rel] = fs.readlinkSync(full);
        continue;
      }
      if (st.isDirectory()) {
        if (name.toLowerCase() === '.git') {
          throw new Error(`隔离副本出现嵌套 .git 目录（${rel}），保留现场并暂停`);
        }
        if (isSensitiveDirPath(rel)) sensitiveDirs.push(rel);
        walk(full, rel, depth + 1);
        continue;
      }
      if (st.isFile()) {
        if (name.toLowerCase() === '.git') {
          throw new Error(`隔离副本出现嵌套 .git 文件（${rel}），保留现场并暂停`);
        }
        if (isSensitiveFilePath(rel)) {
          sensitiveFiles[rel] = hashFileBytes(full, st.size);
        }
        continue;
      }
      throw new Error(`隔离副本出现非常规文件系统对象（${rel}），保留现场并暂停`);
    }
  };

  walk(cwd, '', 0);
  return { sensitiveFiles, sensitiveDirs, symlinks };
}

function diffStringMap(a: Record<string, string>, b: Record<string, string>): string | undefined {
  for (const k of Object.keys(a)) {
    if (b[k] !== a[k]) return k;
  }
  for (const k of Object.keys(b)) {
    if (a[k] !== b[k]) return k;
  }
  return undefined;
}

function diffStringList(a: string[], b: string[]): string | undefined {
  if (a.length !== b.length) {
    const setB = new Set(b);
    for (const x of a) if (!setB.has(x)) return x;
    const setA = new Set(a);
    for (const x of b) if (!setA.has(x)) return x;
  }
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return a[i] ?? b[i];
  }
  return undefined;
}

// 纯文件 API 只读核对：在调用任何 Git 或启动开发客户端前验证工作区、gitdir/commonDir、symlink 与敏感配置。
export function verifyWorktreeStatic(record: WorktreeRecord, project: ProjectRecord): void {
  const projectRoot = canonical(project.root);
  if (!projectRoot || projectRoot !== record.projectRoot) {
    throw new Error('隔离副本与登记项目根不匹配，保留现场并暂停');
  }
  const worktreeRoot = worktreeRootDir();
  if (inside(projectRoot, worktreeRoot) || inside(worktreeRoot, projectRoot)) {
    throw new Error('私有 worktree 目录不得与原工程互相包含');
  }
  const expectedCwd = path.join(worktreeRoot, project.projectId, record.runId);
  const cwdParentSt = lstatOrNull(path.dirname(record.cwd));
  const cwdSt = lstatOrNull(record.cwd);
  const realCwd = canonical(record.cwd);
  if (
    !cwdParentSt ||
    cwdParentSt.isSymbolicLink() ||
    !cwdSt ||
    cwdSt.isSymbolicLink() ||
    !cwdSt.isDirectory() ||
    !realCwd ||
    realCwd !== record.cwd ||
    realCwd !== expectedCwd ||
    !inside(worktreeRoot, realCwd) ||
    realCwd === worktreeRoot ||
    realCwd === projectRoot ||
    inside(projectRoot, realCwd) ||
    inside(realCwd, projectRoot)
  ) {
    throw new Error('隔离副本路径或符号链接核验失败，保留现场并暂停');
  }

  const expectedCommonDir = resolveRepoCommonDirStatic(projectRoot);
  const commonSt = lstatOrNull(record.commonDir);
  const realCommon = canonical(record.commonDir);
  if (
    !commonSt ||
    commonSt.isSymbolicLink() ||
    !commonSt.isDirectory() ||
    !realCommon ||
    realCommon !== record.commonDir ||
    realCommon !== expectedCommonDir ||
    inside(realCwd, realCommon)
  ) {
    throw new Error('隔离副本 commonDir 不可信，保留现场并暂停');
  }
  const worktreesAdminRoot = path.join(realCommon, 'worktrees');
  const gitDirSt = lstatOrNull(record.gitDir);
  const realGitDir = canonical(record.gitDir);
  if (
    !gitDirSt ||
    gitDirSt.isSymbolicLink() ||
    !gitDirSt.isDirectory() ||
    !realGitDir ||
    realGitDir !== record.gitDir ||
    realGitDir === worktreesAdminRoot ||
    !inside(worktreesAdminRoot, realGitDir) ||
    inside(realCwd, realGitDir)
  ) {
    throw new Error('隔离副本 gitdir 不可信，保留现场并暂停');
  }

  for (const forbidden of ['config', 'config.worktree', 'hooks', path.join('info', 'attributes')]) {
    if (lstatOrNull(path.join(realGitDir, forbidden))) {
      throw new Error(`隔离副本 gitdir 出现异常配置或 hooks（${forbidden}），保留现场并暂停`);
    }
  }
  const headText = readPlainSmallFile(path.join(realGitDir, 'HEAD'), 256).trim();
  if (headText !== record.baseRevision) {
    throw new Error('隔离副本 HEAD 已偏离登记基线（可能存在提交或切换），保留现场并暂停');
  }
  const backPointer = readPlainSmallFile(path.join(realGitDir, 'gitdir')).trim();
  const backDir = canonical(path.dirname(backPointer));
  if (!backDir || backDir !== realCwd || path.basename(backPointer) !== '.git') {
    throw new Error('隔离副本 gitdir 反向绑定不一致，保留现场并暂停');
  }
  const commonPointer = readPlainSmallFile(path.join(realGitDir, 'commondir')).trim();
  const resolvedCommon = canonical(path.resolve(realGitDir, commonPointer));
  if (!resolvedCommon || resolvedCommon !== realCommon) {
    throw new Error('隔离副本 commondir 绑定不一致，保留现场并暂停');
  }

  const dotGitPath = path.join(realCwd, '.git');
  const dotGitSt = lstatOrNull(dotGitPath);
  if (!dotGitSt || dotGitSt.isSymbolicLink() || !dotGitSt.isFile()) {
    throw new Error('隔离副本 .git 被替换、删除或改为目录/符号链接，保留现场并暂停');
  }
  const pointedGitDir = parseGitdirPointer(readPlainSmallFile(dotGitPath), realCwd);
  if (pointedGitDir !== realGitDir) {
    throw new Error('隔离副本 .git 指向被篡改，保留现场并暂停');
  }

  const audit = scanWorktreeTree(realCwd);
  const changedLink = diffStringMap(audit.symlinks, record.baselineSymlinks);
  if (changedLink !== undefined) {
    throw new Error(`隔离副本引入或修改了符号链接（${changedLink}），保留现场并暂停`);
  }
  const changedDir = diffStringList(audit.sensitiveDirs, record.baselineSensitiveDirs);
  if (changedDir !== undefined) {
    throw new Error(`隔离副本引入或变更了敏感配置目录（${changedDir}），保留现场并暂停`);
  }
  const changedSensitive = diffStringMap(audit.sensitiveFiles, record.baselineSensitive);
  if (changedSensitive !== undefined) {
    throw new Error(`隔离副本引入或修改了敏感配置文件（${changedSensitive}），保留现场并暂停`);
  }
}

async function verifyWorktree(record: WorktreeRecord, project: ProjectRecord, gitBin: string): Promise<void> {
  verifyWorktreeStatic(record, project);
  const top = canonical((await gitWorktree(gitBin, record, ['rev-parse', '--show-toplevel'])).stdout.trim());
  if (!top || top !== record.cwd) throw new Error('开发目录不是预期的独立 worktree');
  const resolvedGitDir = canonical(
    path.resolve(record.cwd, (await gitWorktree(gitBin, record, ['rev-parse', '--git-dir'])).stdout.trim()),
  );
  if (!resolvedGitDir || resolvedGitDir !== record.gitDir) throw new Error('隔离副本 gitdir 校验不一致');
  const resolvedCommon = canonical(
    path.resolve(record.cwd, (await gitWorktree(gitBin, record, ['rev-parse', '--git-common-dir'])).stdout.trim()),
  );
  if (!resolvedCommon || resolvedCommon !== record.commonDir) throw new Error('隔离副本 commonDir 校验不一致');
  const head = (await gitWorktree(gitBin, record, ['rev-parse', 'HEAD'])).stdout.trim();
  if (head !== record.baseRevision) throw new Error('隔离副本已有提交或基线变化，暂停待查');
}

// 授权只对派发时的项目、阶段、工作区与基线有效，禁止在 Hub 核对后换目标。
function checkToolTarget(tool: 'prepare' | 'collect', project: ProjectRecord, manifest: Manifest,
  base: string, worktree = ''): void {
  const expected = proc.env.SAYHI_APPROVED_TOOL_TARGET;
  if (expected === undefined) return;
  const source = tool === 'prepare' ? 'design' : 'develop';
  const fields = [project.projectId, manifest.runId, 'develop', tool,
    manifest.stages[source]?.attemptId ?? '', project.root, base, worktree];
  const digest = crypto.createHash('sha256').update(fields.join('\0')).digest('hex');
  if (digest !== expected) throw new Error('隔离工具目标发生变化，未使用原授权');
}

export async function prepareWorktree(
  project: ProjectRecord,
  manifest: Manifest,
  gitBin: string,
  boundBase?: string,
): Promise<WorktreeRecord> {
  const root = canonical(project.root);
  if (!root) throw new Error('项目根不可用');
  const worktreeRoot = worktreeRootDir();
  if (inside(root, worktreeRoot) || inside(worktreeRoot, root)) {
    throw new Error('私有 worktree 目录不得与原工程互相包含');
  }
  const commonDir = resolveRepoCommonDirStatic(root);
  const top = canonical((await gitRepo(gitBin, root, ['rev-parse', '--show-toplevel'])).stdout.trim());
  if (top !== root) throw new Error('登记项目根必须恰好是 Git 仓库根');
  const baseRevision = (await gitRepo(gitBin, root, ['rev-parse', 'HEAD'])).stdout.trim();
  if (!/^[a-f0-9]{40,64}$/.test(baseRevision)) throw new Error('无法确认仓库基线');
  checkToolTarget('prepare', project, manifest, baseRevision);
  const existing = loadWorktree(project.projectId, manifest.runId);
  if (existing) {
    if (boundBase) {
      if (existing.baseRevision !== boundBase) throw new Error('隔离副本与工单绑定不符');
    } else if (existing.baseRevision !== baseRevision && manifest.stages.develop?.status !== 'done') {
      throw new Error('原仓库基线已变化且开发尚未完成，保留现场并暂停');
    }
    await verifyWorktree(existing, project, gitBin);
    return existing;
  }
  const parent = path.join(homeRoot(), 'worktrees', project.projectId);
  const cwd = path.join(parent, manifest.runId);
  if (lstatOrNull(cwd)) throw new Error('隔离目录已存在但没有可信登记，拒绝复用');
  if (boundBase && baseRevision !== boundBase) throw new Error('工单绑定后项目基线发生变化，未新建隔离目录');
  fs.mkdirSync(parent, { recursive: true, mode: 0o700 });
  await gitRepo(gitBin, root, ['worktree', 'add', '--detach', cwd, baseRevision]);
  const realCwd = canonical(cwd);
  if (!realCwd) throw new Error('隔离副本创建后不可读');
  const dotGitPath = path.join(realCwd, '.git');
  const dotGitSt = lstatOrNull(dotGitPath);
  if (!dotGitSt || dotGitSt.isSymbolicLink() || !dotGitSt.isFile()) {
    throw new Error('隔离副本创建后 .git 绑定无效');
  }
  const gitDir = parseGitdirPointer(readPlainSmallFile(dotGitPath), realCwd);
  const baseline = scanWorktreeTree(realCwd);
  const record: WorktreeRecord = {
    version: VERSION,
    projectId: project.projectId,
    runId: manifest.runId,
    baseRevision,
    cwd: realCwd,
    gitDir,
    commonDir,
    projectRoot: root,
    baselineSensitive: baseline.sensitiveFiles,
    baselineSensitiveDirs: baseline.sensitiveDirs,
    baselineSymlinks: baseline.symlinks,
    createdAt: new Date().toISOString(),
  };
  await verifyWorktree(record, project, gitBin);
  const workspacePaths = await collectWorktreePaths(gitBin, record, project.projectId, manifest);
  if (workspacePaths.length > 0) record.workspacePaths = workspacePaths;
  writeJson(worktreeFile(project.projectId, manifest.runId), record);
  return record;
}

function artifactText(projectId: string, runId: string, manifest: Manifest, kind: 'design' | 'summary'): string {
  const artifact = latestArtifact(manifest, kind);
  if (!artifact) return '';
  const file = artifactPath(projectId, runId, artifact.file);
  const text = file ? readText(file) : undefined;
  if (text === undefined || !text.trim()) throw new Error(`${kind} 产物不可读，不能继续交接`);
  return text;
}

export function autonomyPrompt(
  manifest: Manifest,
  stage: string,
  model = '',
  options?: { designPlainRetry?: boolean; revisionHandoff?: RevisionHandoff },
): string {
  const base = `公开需求：\n${manifest.brief}`;
  if (stage === 'design') {
    const retryPrefix = options?.designPlainRetry
      ? '【纯文本续跑强约束】上一轮设计尝试因试图调用只读文件工具被权限拒绝而未通过。本轮为全新纯文本无工具会话，严禁发起任何工具调用（包括 read_file 等只读探测），请直接仅凭下方给定材料一次性输出完整设计。\n\n'
      : '';
    return [
      `${retryPrefix}【阶段角色与硬约束：纯文本设计会话（零工具）】`,
      '1. 职责边界：你只负责基于下方给定的公开需求直接完成设计交接，供后续独立开发会话在隔离 worktree 中自行定位源码并实施。',
      '2. 严禁工具：本会话为纯文本无工具环境，没有任何文件、检索、命令或网络工具可用；严禁调用任何工具（包括 read_file、列目录、搜索等只读检查），否则本轮会立即失败。',
      '3. 路径说明：需求中若提及文件路径、类名或模块名，仅供后续开发阶段定位参考，本设计阶段禁止尝试读取或核验本地源码；需在代码层面核实的细节，请写明为开发阶段的核验步骤，不要自行读文件。',
      '4. 自足输出：下方给定材料已足够完成本阶段设计，请直接输出结构清晰、可供新会话直接实施的完整设计，包含目标与范围、核心方案、文件建议、实施步骤与验收要点；不要写代码补丁。',
      '',
      base,
      '',
      '再次确认：仅基于以上公开需求直接输出完整纯文本设计，不要调用任何工具。',
    ].join('\n');
  }
  if (stage === 'develop') {
    if (options?.revisionHandoff) {
      const h = options.revisionHandoff;
      const blockerLines = h.blockers.map((b, idx) => {
        const tag = b.origin === 'LEGACY' ? '遗留 LEGACY' : '新增 NEW';
        const filePart = b.filePath ? ` [${b.filePath}]` : '';
        return `${idx + 1}. [${tag}]${filePart} ${b.text}`;
      });
      const targetFiles = h.affectedFiles.length > 0 ? h.affectedFiles : h.diffFiles;
      const extraDiffFiles = h.diffFiles.filter((f) => !targetFiles.includes(f));
      return [
        `【受控修订退回交接 · 第 ${h.round} 轮（仅交接确切阻断与受影响文件）】`,
        `根单：${h.projectId}/${h.runId}`,
        `固定基线：${h.baseline}`,
        `上一版补丁摘要：${h.previousPatchSha256}`,
        ...(h.previousReviewSha256 ? [`对应复核回执摘要：${h.previousReviewSha256}`] : []),
        '',
        '确切阻断项（必须逐条修复，不要引入无关改动）：',
        ...blockerLines,
        '',
        '受影响文件清单：',
        ...(targetFiles.length > 0 ? targetFiles.map((f) => `- ${f}`) : ['- （阻断未指定单文件，请按当前差异范围定位）']),
        ...(extraDiffFiles.length > 0
          ? ['', '同单其余当前差异文件（仅供边界核对，无阻断勿随意改动）：', ...extraDiffFiles.map((f) => `- ${f}`)]
          : []),
        '',
        '实施约束：你只在当前独立 worktree 中针对以上确切阻断项修复受影响文件，保留其他已生效改动，不得写原工程或私有数据目录，不得提交、合并、推送，不要读取或更改凭据与忽略文件。完成后请简要逐条列出针对各阻断项的实际修改与未验证事项。',
      ].join('\n');
    }
    const design = artifactText(manifest.projectId, manifest.runId, manifest, 'design');
    return `${base}\n\n上一设计阶段的真实完整输出：\n${design}\n\n你只在当前独立 worktree 中实现，不得写原工程或私有数据目录，不得提交、合并、推送。可以修改源码，但不要读取或更改凭据与忽略文件。完成后简要说明真实改动与未验证事项。`;
  }
  if (stage === 'review') {
    const summary = artifactText(manifest.projectId, manifest.runId, manifest, 'summary');
    const developModel = manifest.stages.develop?.model ?? '';
    const identity =
      model && developModel && model === developModel
        ? '你是全新独立会话的只读复核者（同模型不同独立会话，无开发上下文）。'
        : developModel
          ? '你是全新独立会话的只读复核者，与实现者不同模型。'
          : '你是全新独立会话的只读复核者（无开发上下文）。';
    return `${base}\n\n上一开发阶段的真实完整输出：\n${summary || '（原工单未登记开发摘要；请只依据下列全量补丁独立复核。）'}\n\n${identity}禁止调用任何工具、读取文件、修改文件、执行命令或访问网络；请严格检查完整补丁的正确性、安全性与需求覆盖，保持同等独立复核门槛。`;
  }
  throw new Error('未知自主调度阶段');
}

export async function collectWorktreePatch(
  project: ProjectRecord,
  manifest: Manifest,
  gitBin: string,
): Promise<string> {
  const record = loadWorktree(project.projectId, manifest.runId);
  if (!record) throw new Error('缺少可信隔离副本登记');
  checkToolTarget('collect', project, manifest, record.baseRevision, record.cwd);
  await verifyWorktree(record, project, gitBin);
  const tmpIndex = path.join(runDir(project.projectId, manifest.runId), `autonomy-index-${crypto.randomUUID()}`);
  try {
    // 独立受信临时索引：从基线树重建，不依赖工作区索引；intent-to-add 使 diff 包含全部新增普通文件且不提交。
    await gitWorktree(gitBin, record, ['read-tree', record.baseRevision], '', 4096, tmpIndex);
    await gitWorktree(gitBin, record, ['add', '--intent-to-add', '--', '.'], '', 4096, tmpIndex);
    const patch = (
      await gitWorktree(
        gitBin,
        record,
        [
          'diff',
          '--binary',
          '--full-index',
          '--no-ext-diff',
          '--no-textconv',
          '--no-color',
          '--src-prefix=a/',
          '--dst-prefix=b/',
          record.baseRevision,
          '--',
        ],
        '',
        MAX_ARTIFACT_BYTES + 1,
        tmpIndex,
      )
    ).stdout;
    if (!patch.trim() || !/^(diff --git |--- |\+\+\+ |@@ )/m.test(patch)) {
      throw new Error('隔离副本没有可登记的完整改动');
    }
    if (utf8Bytes(patch) > MAX_ARTIFACT_BYTES) throw new Error('完整补丁超过产物上限，未截断、未登记');
    if (hasSecret(patch)) throw new Error('完整补丁疑似包含凭据，拒绝登记；已有编辑保留在隔离副本');
    // 当前副本应精确处于补丁的新侧；反向 apply --check 不修改任何文件，可校验补丁完整性。
    const checked = await gitWorktreeRaw(
      gitBin,
      record,
      ['apply', '--check', '--reverse', '--whitespace=nowarn', '-'],
      patch,
      4096,
      tmpIndex,
    );
    if (checked.code !== 0) throw new Error('完整补丁未通过 git apply --check，保留现场并暂停');
    return patch;
  } finally {
    try {
      fs.unlinkSync(tmpIndex);
    } catch {
      // 临时索引未生成或已删除，忽略
    }
  }
}

// ---------- SH-05 单工单软预算存储、离线快照核算与下发前闸门（与 Hub ExternalBudgetStore / SH-01 账本同口径） ----------

export const BUDGET_SCHEMA_VERSION = 1;
export const BUDGET_MAX_TOKENS = 1_000_000_000_000;
export const BUDGET_MAX_REASON_LENGTH = 300;
export const BUDGET_MAX_HISTORY = 100;
export const BUDGET_SCOPE_SINGLE_RUN = 'SINGLE_RUN';
export const BUDGET_SCOPE_RUN_WITH_LINKED_REVISIONS = 'RUN_WITH_LINKED_REVISIONS';

export type RunBudgetHistoryEntry = {
  version: number;
  updatedAt: string;
  operator: string;
  source: string;
  scope: string;
  prevSoftLimitTokens: number | null;
  newSoftLimitTokens: number | null;
  prevReviewReserveTokens: number | null;
  newReviewReserveTokens: number | null;
  includeScheduling: boolean;
  includeLinkedRevisions: boolean;
  reason: string;
};

export type RunBudgetRecord = {
  schemaVersion: number;
  projectId: string;
  runId: string;
  scope: string;
  softLimitTokens: number;
  reviewReserveTokens: number;
  includeScheduling: boolean;
  includeLinkedRevisions: boolean;
  version: number;
  updatedAt: string;
  history: RunBudgetHistoryEntry[];
};

export type RunBudgetSnapshot = {
  mode: 'offline-receipt-budget';
  projectId: string;
  runId: string;
  targetStage: string;
  configured: boolean;
  scope: string;
  scopeRunId: string;
  inheritedFromParent: boolean;
  version: number;
  measuredAt: string;
  latestReceiptAt: string;
  softLimitTokens: number | null;
  reviewReserveTokens: number | null;
  knownExecutionTokens: number;
  knownSchedulingTokens: number;
  countedUsageTokens: number;
  knownReceiptCount: number;
  unconfirmedCount: number;
  unconfirmedRefs: string[];
  completeness: 'COMPLETE' | 'PARTIAL_UNCONFIRMED';
  remainingTotalTokens: number | null;
  remainingAfterReserveTokens: number | null;
  overrunTokens: number;
  reserveShortfallTokens: number;
  nonReviewDispatchAllowed: boolean;
  reviewDispatchAllowed: boolean;
  stageAllowed: boolean;
  status: 'UNCONFIGURED' | 'OK' | 'RESERVE_ONLY' | 'LIMIT_REACHED' | 'EXCEEDED';
  statusLabel: string;
  pendingSteps: string[];
  deficitTokens: number;
  pauseSummary: string;
  nextStep: string;
  accountingBasis: {
    ledgerSource: 'SH-01';
    unit: 'tokens';
    includesExecution: true;
    includesScheduling: boolean;
    includesCache: true;
    includesRetries: true;
    includesShardedReviews: true;
    includesSameRunRevisions: true;
    includesLinkedRevisions: boolean;
    dedupRule: string;
    summaryText: string;
  };
  providerQuota5h: {
    observed: boolean;
    status: 'NONE' | 'ACTIVE' | 'EXPIRED' | 'OBSERVED';
    resetAt: string;
    summaryText: string;
  };
  history: RunBudgetHistoryEntry[];
  notice: string;
};

const BUDGET_SOFT_LIMIT_NOTICE =
  '软上限在下一次模型调用前生效，无法中途截断已发出的单次长调用；供应商五小时限额独立显示，未配置时不替用户决定充值或切换。';
const BUDGET_PARTIAL_GROUP_RE = /.*\d+\s*\/\s*\d+\s*(?:组|终态|[：:]).*/;
const BUDGET_REVIEW_PART_TITLE_RE = /^分片独立复核\s*\d+\s*\/\s*\d+.*|.*分片独立复核[\s\S]*非审批回执.*/;

export function budgetFile(projectId: string, runId: string): string {
  return path.join(homeRoot(), 'budgets', projectId, `${runId}.json`);
}

function budgetLockFile(projectId: string, runId: string): string {
  return path.join(homeRoot(), 'budgets', '.locks', `${projectId}-${runId}.lock`);
}

function budgetCanonicalAgent(agent: string): string {
  const a = (agent || '').trim();
  switch (a.toLowerCase()) {
    case 'claude':
    case 'claude code':
    case 'claude-code':
      return 'Claude Code';
    case 'mcode':
    case 'minimax code':
    case 'minimax-code':
      return 'MiniMax Code';
    case 'agy':
    case 'antigravity':
      return 'Antigravity';
    case 'codex':
      return 'Codex';
    default:
      return a;
  }
}

function budgetStageLabel(stage: string): string {
  if (stage === 'design') return '设计';
  if (stage === 'develop') return '开发';
  if (stage === 'review') return '复核';
  if (stage === 'orchestrate') return '调度';
  return stage;
}

function budgetFormatNum(n: number): string {
  return String(Math.round(n)).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
}

function budgetNormalizeReason(raw: string): string {
  if (typeof raw !== 'string') throw new Error('请填写变更依据（--reason）');
  let cleaned = '';
  let inBreak = false;
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i);
    if (code === 9 || code === 10 || code === 13) {
      if (!inBreak) {
        cleaned += ' ';
        inBreak = true;
      }
    } else if (code < 32 || (code >= 127 && code <= 159)) {
      throw new Error('变更依据包含非法控制字符');
    } else {
      cleaned += raw[i]!;
      inBreak = false;
    }
  }
  const normalized = cleaned.trim();
  if (!normalized) throw new Error('变更依据不能为空');
  if (normalized.length > BUDGET_MAX_REASON_LENGTH) {
    throw new Error(`变更依据不能超过 ${BUDGET_MAX_REASON_LENGTH} 字`);
  }
  if (hasSecret(normalized)) {
    throw new Error('变更依据疑似包含凭据，已拒绝写入');
  }
  return normalized;
}

function parseBudgetRecord(raw: unknown, projectId: string, runId: string): RunBudgetRecord | undefined {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return undefined;
  const v = raw as Record<string, unknown>;
  if (v.schemaVersion !== BUDGET_SCHEMA_VERSION) return undefined;
  if (v.projectId !== projectId || v.runId !== runId) return undefined;
  const softLimit = v.softLimitTokens;
  const reserve = v.reviewReserveTokens === undefined ? 0 : v.reviewReserveTokens;
  const version = v.version;
  if (
    typeof softLimit !== 'number' ||
    !Number.isSafeInteger(softLimit) ||
    softLimit <= 0 ||
    softLimit > BUDGET_MAX_TOKENS
  ) {
    return undefined;
  }
  if (typeof reserve !== 'number' || !Number.isSafeInteger(reserve) || reserve < 0 || reserve > softLimit) {
    return undefined;
  }
  if (typeof version !== 'number' || !Number.isSafeInteger(version) || version < 1) return undefined;
  const includeScheduling = v.includeScheduling === true;
  const includeLinkedRevisions = v.includeLinkedRevisions === true;
  const rawScope = typeof v.scope === 'string' ? v.scope : '';
  const scope =
    rawScope === BUDGET_SCOPE_SINGLE_RUN || rawScope === BUDGET_SCOPE_RUN_WITH_LINKED_REVISIONS
      ? rawScope
      : includeLinkedRevisions
        ? BUDGET_SCOPE_RUN_WITH_LINKED_REVISIONS
        : BUDGET_SCOPE_SINGLE_RUN;
  const history: RunBudgetHistoryEntry[] = [];
  if (Array.isArray(v.history)) {
    for (const item of v.history) {
      if (!item || typeof item !== 'object' || Array.isArray(item)) continue;
      const h = item as Record<string, unknown>;
      history.push({
        version: typeof h.version === 'number' && Number.isSafeInteger(h.version) ? h.version : 0,
        updatedAt: typeof h.updatedAt === 'string' ? h.updatedAt : '',
        operator: typeof h.operator === 'string' ? h.operator : '',
        source: typeof h.source === 'string' ? h.source : '',
        scope: typeof h.scope === 'string' ? h.scope : '',
        prevSoftLimitTokens:
          typeof h.prevSoftLimitTokens === 'number' && Number.isSafeInteger(h.prevSoftLimitTokens)
            ? h.prevSoftLimitTokens
            : null,
        newSoftLimitTokens:
          typeof h.newSoftLimitTokens === 'number' && Number.isSafeInteger(h.newSoftLimitTokens)
            ? h.newSoftLimitTokens
            : null,
        prevReviewReserveTokens:
          typeof h.prevReviewReserveTokens === 'number' && Number.isSafeInteger(h.prevReviewReserveTokens)
            ? h.prevReviewReserveTokens
            : null,
        newReviewReserveTokens:
          typeof h.newReviewReserveTokens === 'number' && Number.isSafeInteger(h.newReviewReserveTokens)
            ? h.newReviewReserveTokens
            : null,
        includeScheduling: h.includeScheduling === true,
        includeLinkedRevisions: h.includeLinkedRevisions === true,
        reason: typeof h.reason === 'string' ? h.reason : '',
      });
    }
  }
  return {
    schemaVersion: BUDGET_SCHEMA_VERSION,
    projectId,
    runId,
    scope,
    softLimitTokens: softLimit,
    reviewReserveTokens: reserve,
    includeScheduling,
    includeLinkedRevisions,
    version,
    updatedAt: typeof v.updatedAt === 'string' ? v.updatedAt : '',
    history,
  };
}

export function loadRunBudget(projectId: string, runId: string): RunBudgetRecord | undefined {
  if (!ID_RE.test(projectId) || !ID_RE.test(runId)) return undefined;
  const text = readText(budgetFile(projectId, runId), 262144);
  if (!text) return undefined;
  try {
    return parseBudgetRecord(JSON.parse(text), projectId, runId);
  } catch {
    return undefined;
  }
}

function sleepBudgetMs(ms: number): Promise<void> {
  return new Promise((resolve) => {
    setTimer(() => resolve(), ms);
  });
}

function tryCreateBudgetLockFile(file: string, token: string): boolean {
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

function releaseBudgetLockFile(file: string, token: string): void {
  const cur = readText(file, 128);
  if (cur !== undefined && cur.trim() === token) {
    removeFile(file);
  }
}

function tryReclaimDeadBudgetLock(lockFile: string, newToken: string): boolean {
  const guardFile = `${lockFile}.recover`;
  const guardToken = `${proc.pid}:${crypto.randomUUID()}`;
  if (!tryCreateBudgetLockFile(guardFile, guardToken)) return false;
  try {
    const existing = readText(lockFile, 128);
    if (!existing || !existing.trim()) return false;
    const head = existing.trim().split(':')[0] ?? '';
    const pid = Number.parseInt(head, 10);
    if (!Number.isInteger(pid) || pid <= 0 || pid === proc.pid) return false;
    if (pidState(pid) !== 'dead') return false;
    if (readText(lockFile, 128) !== existing) return false;
    removeFile(lockFile);
    return tryCreateBudgetLockFile(lockFile, newToken);
  } finally {
    releaseBudgetLockFile(guardFile, guardToken);
  }
}

async function withBudgetLock<T>(projectId: string, runId: string, fn: () => T): Promise<T> {
  const file = budgetLockFile(projectId, runId);
  ensureDir(path.dirname(file));
  const token = `${proc.pid}:${crypto.randomUUID()}`;
  const deadline = Date.now() + 1500;
  let acquired = false;
  while (true) {
    if (tryCreateBudgetLockFile(file, token) || tryReclaimDeadBudgetLock(file, token)) {
      acquired = true;
      break;
    }
    if (Date.now() >= deadline) break;
    await sleepBudgetMs(25);
  }
  if (!acquired) {
    throw new Error('本单预算正被另一操作修改，请稍后核对后再试');
  }
  try {
    return fn();
  } finally {
    releaseBudgetLockFile(file, token);
  }
}

function isRunDecided(projectId: string, runId: string, manifest: Manifest): boolean {
  if (manifest.state === 'approved' || manifest.state === 'rejected') return true;
  const patch = latestArtifact(manifest, 'patch');
  const receipt = latestArtifact(manifest, 'receipt');
  if (!patch) return false;
  return listDecisions(projectId, runId).some((d) => {
    if (d.decision !== 'approve' && d.decision !== 'reject') return false;
    if (d.patchSha256 !== patch.sha256) return false;
    return d.decision === 'approve'
      ? Boolean(receipt && d.reviewSha256 === receipt.sha256)
      : !d.reviewSha256 || Boolean(receipt && d.reviewSha256 === receipt.sha256);
  });
}

export async function updateRunBudget(
  projectId: string,
  runId: string,
  input: {
    softLimitTokens: number;
    reviewReserveTokens: number;
    includeScheduling?: boolean;
    includeLinkedRevisions?: boolean;
    expectedVersion: number;
    reason: string;
    source?: string;
  },
): Promise<RunBudgetRecord> {
  if (!ID_RE.test(projectId) || !UUID_RE.test(runId)) {
    throw new Error('非法项目或工单标识');
  }
  if (
    !Number.isSafeInteger(input.softLimitTokens) ||
    input.softLimitTokens <= 0 ||
    input.softLimitTokens > BUDGET_MAX_TOKENS
  ) {
    throw new Error('本单软上限必须是正整数（Token）');
  }
  if (
    !Number.isSafeInteger(input.reviewReserveTokens) ||
    input.reviewReserveTokens < 0 ||
    input.reviewReserveTokens > input.softLimitTokens
  ) {
    throw new Error('复核预留额度必须介于 0 与本单软上限之间');
  }
  if (!Number.isSafeInteger(input.expectedVersion) || input.expectedVersion < 0) {
    throw new Error('--expected-version 必须是非负整数');
  }
  const reason = budgetNormalizeReason(input.reason);

  return withBudgetLock(projectId, runId, () => {
    const manifest = loadManifest(projectId, runId);
    if (!manifest) throw new Error(`run ${runId} 不存在`);
    if (isRunDecided(projectId, runId, manifest)) {
      throw new Error('已审批或已决定工单不开放预算写入');
    }
    const existing = loadRunBudget(projectId, runId);
    const currentVersion = existing ? existing.version : 0;
    if (input.expectedVersion !== currentVersion) {
      throw new Error(
        `本单预算已被更新（当前版本 v${currentVersion}，提交版本 v${input.expectedVersion}），已阻止并发或旧版本重复修改；请先用 autonomy budget 查看最新版本号`,
      );
    }
    const includeScheduling =
      input.includeScheduling !== undefined ? input.includeScheduling : (existing?.includeScheduling ?? false);
    const includeLinkedRevisions =
      input.includeLinkedRevisions !== undefined
        ? input.includeLinkedRevisions
        : (existing?.includeLinkedRevisions ?? false);
    if (
      existing &&
      existing.softLimitTokens === input.softLimitTokens &&
      existing.reviewReserveTokens === input.reviewReserveTokens &&
      existing.includeScheduling === includeScheduling &&
      existing.includeLinkedRevisions === includeLinkedRevisions
    ) {
      throw new Error('本单预算数值与当前配置一致，未产生变更');
    }
    const nextVersion = currentVersion + 1;
    const scope = includeLinkedRevisions ? BUDGET_SCOPE_RUN_WITH_LINKED_REVISIONS : BUDGET_SCOPE_SINGLE_RUN;
    const now = new Date().toISOString();
    const history: RunBudgetHistoryEntry[] = [...(existing?.history ?? [])];
    history.push({
      version: nextVersion,
      updatedAt: now,
      operator: 'local-user',
      source: input.source ?? 'cli',
      scope,
      prevSoftLimitTokens: existing ? existing.softLimitTokens : null,
      newSoftLimitTokens: input.softLimitTokens,
      prevReviewReserveTokens: existing ? existing.reviewReserveTokens : null,
      newReviewReserveTokens: input.reviewReserveTokens,
      includeScheduling,
      includeLinkedRevisions,
      reason,
    });
    const trimmedHistory = history.length > BUDGET_MAX_HISTORY ? history.slice(history.length - BUDGET_MAX_HISTORY) : history;
    const record: RunBudgetRecord = {
      schemaVersion: BUDGET_SCHEMA_VERSION,
      projectId,
      runId,
      scope,
      softLimitTokens: input.softLimitTokens,
      reviewReserveTokens: input.reviewReserveTokens,
      includeScheduling,
      includeLinkedRevisions,
      version: nextVersion,
      updatedAt: now,
      history: trimmedHistory,
    };
    writeJson(budgetFile(projectId, runId), record);
    return record;
  });
}

function isBudgetValidKnown(t: Tokens | undefined): boolean {
  return Boolean(t && t.known === true && typeof t.total === 'number' && Number.isSafeInteger(t.total) && t.total >= 0);
}

function isBudgetCodexMeter(e: EventRecord): boolean {
  if (e.type !== 'usage') return false;
  if (budgetCanonicalAgent(e.agent) !== 'Codex') return false;
  if (e.stage !== 'orchestrate') return false;
  if (e.provenance === 'hook' && e.source === 'codex-hook:PostModelRequest') return true;
  return e.provenance === 'import' && e.source === 'codex-meter' && Boolean(e.eventId);
}

function budgetStageOf(e: EventRecord): string {
  const s = e.stage || '';
  if (STAGE_NAMES.includes(s)) return s;
  if (e.type === 'review') return 'review';
  const title = e.title || '';
  if (title.startsWith('M4 开始处理') || title.startsWith('Claude Code 开始修订')) return 'develop';
  if (title.startsWith('开始独立复核') || title.startsWith('开始完整复核 · ')) return 'review';
  if (title === '设计已发起 · 只读分析') return 'design';
  return s;
}

function isBudgetReviewPart(e: EventRecord): boolean {
  if ((e.source || '').startsWith('review-part|')) return true;
  if (e.type !== 'review' && budgetStageOf(e) !== 'review') return false;
  const title = e.title || '';
  return BUDGET_REVIEW_PART_TITLE_RE.test(title) || BUDGET_PARTIAL_GROUP_RE.test(title);
}

function isBudgetStartEvent(e: EventRecord): boolean {
  const title = e.title || '';
  if (e.type === 'meta' && title.startsWith('阶段开始：')) return true;
  return (
    e.type === 'step' &&
    (title.startsWith('M4 开始处理') ||
      title.startsWith('Claude Code 开始修订') ||
      title.startsWith('开始独立复核') ||
      title.startsWith('开始完整复核 · ') ||
      title === '设计已发起 · 只读分析')
  );
}

function budgetLaterIso(a: string, b: string): string {
  const sa = (a || '').trim();
  const sb = (b || '').trim();
  if (!sb) return sa;
  if (!sa) return sb;
  const ta = Date.parse(sa);
  const tb = Date.parse(sb);
  if (Number.isFinite(ta) && Number.isFinite(tb)) return tb > ta ? sb : sa;
  return sb >= sa ? sb : sa;
}

function budgetIsNotAfter(startIso: string, endIso: string): boolean {
  const s = (startIso || '').trim();
  const e = (endIso || '').trim();
  if (!s || !e) return true;
  const ts = Date.parse(s);
  const te = Date.parse(e);
  if (Number.isFinite(ts) && Number.isFinite(te)) return ts <= te;
  return s <= e;
}

export function resolveEffectiveRunBudget(
  projectId: string,
  runId: string,
  manifest: Manifest,
): { config: RunBudgetRecord | undefined; inheritedFromParent: boolean } {
  const own = loadRunBudget(projectId, runId);
  if (own) return { config: own, inheritedFromParent: false };
  const parentId = (manifest.parentRunId ?? '').trim();
  if (parentId && parentId !== runId && UUID_RE.test(parentId)) {
    const parentCfg = loadRunBudget(projectId, parentId);
    const parentManifest = parentCfg ? loadManifest(projectId, parentId) : undefined;
    if (parentCfg && parentCfg.includeLinkedRevisions && parentManifest && !isRunDecided(projectId, parentId, parentManifest)) {
      return { config: parentCfg, inheritedFromParent: true };
    }
  }
  return { config: undefined, inheritedFromParent: false };
}

/**
 * 严格沿用 SH-01 账本同一去重与三态口径，基于本地已有回执离线计算单单软预算快照。
 * 绝不把缺失回执折算为 0；绝不修改磁盘文件或发起模型调用。
 */
export function evaluateRunBudgetOffline(
  projectId: string,
  runId: string,
  manifest: Manifest,
  targetStage = '',
): RunBudgetSnapshot {
  const resolved = resolveEffectiveRunBudget(projectId, runId, manifest);
  const cfg = resolved.config;
  const configured = cfg !== undefined;
  const includeScheduling = Boolean(cfg?.includeScheduling);
  const includeLinked = Boolean(cfg?.includeLinkedRevisions);

  const scopeRuns: { runId: string; manifest: Manifest; events: EventRecord[] }[] = [];
  if (configured && includeLinked) {
    const rootId = cfg.runId;
    const rootManifest = rootId === runId ? manifest : loadManifest(projectId, rootId);
    if (rootManifest) {
      scopeRuns.push({ runId: rootId, manifest: rootManifest, events: listEvents(projectId, rootId) });
      const seen = new Set<string>([rootId]);
      for (const candidate of listRuns(projectId)) {
        if (candidate.parentRunId === rootId && !seen.has(candidate.runId)) {
          seen.add(candidate.runId);
          scopeRuns.push({
            runId: candidate.runId,
            manifest: candidate,
            events: listEvents(projectId, candidate.runId),
          });
        }
      }
    }
  }
  if (scopeRuns.length === 0) {
    scopeRuns.push({ runId, manifest, events: listEvents(projectId, runId) });
  }

  type OwnedEv = { runId: string; ev: EventRecord };
  type ExecSlot = { key: string; primary: OwnedEv; members: OwnedEv[] };
  type SchedSlot = { key: string; primary: OwnedEv };

  const knownExecMap = new Map<string, ExecSlot>();
  const unknownExecMap = new Map<string, ExecSlot>();
  const schedMap = new Map<string, SchedSlot>();

  const execKey = (rid: string, e: EventRecord, known: boolean): string => {
    const sid = (e.sessionId || '').trim();
    if (sid) return `s:${sid}\n${budgetStageOf(e)}`;
    if (!known) {
      const aid = (e.attemptId || '').trim();
      if (aid && !isBudgetReviewPart(e)) return `att:${rid}\n${budgetStageOf(e)}\n${aid}`;
    }
    const eid = (e.eventId || '').trim();
    return `id:${rid}\n${eid || `fp:${e.time}|${e.type}|${budgetStageOf(e)}|${e.attemptId}|${e.model}|${e.title}`}`;
  };

  for (const r of scopeRuns) {
    for (const e of r.events) {
      const owned: OwnedEv = { runId: r.runId, ev: e };
      if (isBudgetCodexMeter(e)) {
        const sKey = e.eventId ? `id:${e.eventId}` : `k:${e.time}\n${e.attemptId}\n${e.sessionId}`;
        const prev = schedMap.get(sKey);
        if (!prev) {
          schedMap.set(sKey, { key: sKey, primary: owned });
        } else if (!isBudgetValidKnown(prev.primary.ev.tokens) && isBudgetValidKnown(e.tokens)) {
          prev.primary = owned;
        }
        continue;
      }
      if (e.type !== 'terminal' && e.type !== 'review') continue;
      const known = isBudgetValidKnown(e.tokens);
      const k = execKey(r.runId, e, known);
      const targetMap = known ? knownExecMap : unknownExecMap;
      const prev = targetMap.get(k);
      if (!prev) {
        targetMap.set(k, { key: k, primary: owned, members: [owned] });
      } else {
        prev.members.push(owned);
        if ((e.time || '') >= (prev.primary.ev.time || '')) prev.primary = owned;
      }
    }
  }

  for (const [k, kSlot] of knownExecMap) {
    const removed = unknownExecMap.get(k);
    if (removed) {
      unknownExecMap.delete(k);
      kSlot.members.push(...removed.members);
    }
  }

  const knownByAttempt = new Map<string, ExecSlot>();
  for (const slot of knownExecMap.values()) {
    for (const m of slot.members) {
      const aid = (m.ev.attemptId || '').trim();
      if (aid && !isBudgetReviewPart(m.ev)) {
        const ak = `${m.runId}\n${budgetStageOf(m.ev)}\n${aid}`;
        if (!knownByAttempt.has(ak)) knownByAttempt.set(ak, slot);
      }
    }
  }
  for (const [k, uSlot] of [...unknownExecMap.entries()]) {
    if ((uSlot.primary.ev.sessionId || '').trim() || isBudgetReviewPart(uSlot.primary.ev)) continue;
    let match: ExecSlot | undefined;
    for (const m of uSlot.members) {
      if ((m.ev.sessionId || '').trim() || isBudgetReviewPart(m.ev)) continue;
      const aid = (m.ev.attemptId || '').trim();
      if (aid) {
        match = knownByAttempt.get(`${m.runId}\n${budgetStageOf(m.ev)}\n${aid}`);
        if (match) break;
      }
    }
    if (match) {
      unknownExecMap.delete(k);
      match.members.push(...uSlot.members);
    }
  }

  const coveredByAttempt = new Set<string>();
  const coveredBySession = new Set<string>();
  const coveredByAny = new Set<string>();
  const coveredNoAttempt = new Map<string, string>();
  const markCovered = (slot: ExecSlot): void => {
    const withAtt = new Set<string>();
    for (const m of slot.members) {
      if ((m.ev.attemptId || '').trim()) withAtt.add(`${m.runId}\n${budgetStageOf(m.ev)}`);
    }
    for (const m of slot.members) {
      const rs = `${m.runId}\n${budgetStageOf(m.ev)}`;
      const aid = (m.ev.attemptId || '').trim();
      const sid = (m.ev.sessionId || '').trim();
      coveredByAny.add(rs);
      if (m.ev.provenance === 'import' || m.ev.source === 'scheduler-review' || (!aid && !withAtt.has(rs))) {
        const prev = coveredNoAttempt.get(rs);
        coveredNoAttempt.set(rs, prev === undefined ? (m.ev.time || '').trim() : budgetLaterIso(prev, m.ev.time || ''));
      }
      if (aid) coveredByAttempt.add(`${rs}\n${aid}`);
      if (sid) coveredBySession.add(`${rs}\n${sid}`);
    }
  };

  let knownExecutionTokens = 0;
  let knownSchedulingTokens = 0;
  let knownReceiptCount = 0;
  let unconfirmedCount = 0;
  const unconfirmedRefs: string[] = [];
  let latestReceiptAt = '';

  const pushRef = (ref: string): void => {
    if (ref && unconfirmedRefs.length < 8) unconfirmedRefs.push(ref);
  };

  for (const slot of knownExecMap.values()) {
    markCovered(slot);
    knownExecutionTokens += slot.primary.ev.tokens.total;
    knownReceiptCount += 1;
    latestReceiptAt = budgetLaterIso(latestReceiptAt, slot.primary.ev.time);
  }
  for (const slot of unknownExecMap.values()) {
    markCovered(slot);
    unconfirmedCount += 1;
    const aid = (slot.primary.ev.attemptId || '').trim();
    pushRef(`${budgetStageLabel(budgetStageOf(slot.primary.ev))}${aid ? `#${aid.slice(0, 8)}` : ''}`);
  }
  for (const slot of schedMap.values()) {
    if (isBudgetValidKnown(slot.primary.ev.tokens)) {
      knownSchedulingTokens += slot.primary.ev.tokens.total;
      if (includeScheduling) knownReceiptCount += 1;
      latestReceiptAt = budgetLaterIso(latestReceiptAt, slot.primary.ev.time);
    } else if (includeScheduling) {
      unconfirmedCount += 1;
      pushRef('调度');
    }
  }

  for (const r of scopeRuns) {
    const stageMissingAdded = new Set<string>();
    for (const sName of STAGE_NAMES) {
      const sv = r.manifest.stages[sName];
      if (!sv) continue;
      const st = (sv.status || '').trim().toLowerCase();
      const aid = (sv.attemptId || '').trim();
      const sid = (sv.sessionId || '').trim();
      const active =
        (st !== '' && st !== 'pending') ||
        Boolean(aid) ||
        Boolean(sv.startedAt) ||
        Boolean(sv.endedAt) ||
        sv.exitCode !== null;
      if (!active) continue;
      const rs = `${r.runId}\n${sName}`;
      const covered =
        (aid !== '' && coveredByAttempt.has(`${rs}\n${aid}`)) ||
        (sid !== '' && coveredBySession.has(`${rs}\n${sid}`)) ||
        (aid === '' && coveredByAny.has(rs)) ||
        (coveredNoAttempt.has(rs) && budgetIsNotAfter(sv.startedAt || '', coveredNoAttempt.get(rs)!));
      if (covered) continue;
      unconfirmedCount += 1;
      stageMissingAdded.add(`${r.runId}|${sName}|${aid}`);
      pushRef(`${budgetStageLabel(sName)}${aid ? `#${aid.slice(0, 8)}` : ''}`);
    }
    const unclosedStarts = new Map<string, EventRecord>();
    for (const e of r.events) {
      if (!isBudgetStartEvent(e)) continue;
      const stg = budgetStageOf(e);
      const aid = (e.attemptId || '').trim();
      if (!STAGE_NAMES.includes(stg) || !aid) continue;
      const rs = `${r.runId}\n${stg}`;
      const aKey = `${rs}\n${aid}`;
      const mKey = `${r.runId}|${stg}|${aid}`;
      if (coveredByAttempt.has(aKey) || stageMissingAdded.has(mKey)) continue;
      if (e.sessionId && coveredBySession.has(`${rs}\n${e.sessionId.trim()}`)) {
        coveredByAttempt.add(aKey);
        unclosedStarts.delete(aKey);
        continue;
      }
      if (coveredNoAttempt.has(rs) && budgetIsNotAfter(e.time || '', coveredNoAttempt.get(rs)!)) {
        unclosedStarts.delete(aKey);
        continue;
      }
      if (!unclosedStarts.has(aKey)) unclosedStarts.set(aKey, e);
    }
    for (const e of unclosedStarts.values()) {
      unconfirmedCount += 1;
      pushRef(`${budgetStageLabel(budgetStageOf(e))}#${e.attemptId.slice(0, 8)}`);
    }
  }

  const countedUsageTokens = includeScheduling
    ? knownExecutionTokens + knownSchedulingTokens
    : knownExecutionTokens;
  const softLimit = configured ? cfg.softLimitTokens : null;
  const reviewReserve = configured ? cfg.reviewReserveTokens : null;
  const remainingTotalTokens = configured ? Math.max(0, cfg.softLimitTokens - countedUsageTokens) : null;
  const remainingAfterReserveTokens = configured
    ? Math.max(0, cfg.softLimitTokens - cfg.reviewReserveTokens - countedUsageTokens)
    : null;
  const overrunTokens = configured ? Math.max(0, countedUsageTokens - cfg.softLimitTokens) : 0;
  const reserveShortfallTokens = configured
    ? Math.max(0, countedUsageTokens + cfg.reviewReserveTokens - cfg.softLimitTokens)
    : 0;
  const nonReviewDispatchAllowed = !configured || cfg.softLimitTokens - cfg.reviewReserveTokens - countedUsageTokens > 0;
  const reviewDispatchAllowed = !configured || cfg.softLimitTokens - countedUsageTokens > 0;

  const effectiveStage =
    targetStage && STAGE_NAMES.includes(targetStage)
      ? targetStage
      : STAGE_NAMES.find((s) => manifest.stages[s]?.status !== 'done') ?? (manifest.currentStage || 'design');
  const stageAllowed = effectiveStage === 'review' ? reviewDispatchAllowed : nonReviewDispatchAllowed;

  const pendingSteps: string[] = [];
  let reached = false;
  for (const s of STAGE_NAMES) {
    if (s === effectiveStage) reached = true;
    if (reached || manifest.stages[s]?.status !== 'done') pendingSteps.push(s);
  }
  const deficitTokens = configured
    ? effectiveStage === 'review'
      ? Math.max(0, countedUsageTokens - cfg.softLimitTokens)
      : reserveShortfallTokens
    : 0;

  let status: RunBudgetSnapshot['status'] = 'UNCONFIGURED';
  let statusLabel = '未设置预算';
  if (configured) {
    if (overrunTokens > 0) {
      status = 'EXCEEDED';
      statusLabel = '已超出软上限';
    } else if (!reviewDispatchAllowed) {
      status = 'LIMIT_REACHED';
      statusLabel = '已达软上限';
    } else if (!nonReviewDispatchAllowed) {
      status = 'RESERVE_ONLY';
      statusLabel = '仅余复核预留';
    } else {
      status = 'OK';
      statusLabel = '额度充足';
    }
  }

  let pauseSummary = '';
  let nextStep = '';
  if (configured && !stageAllowed) {
    const stageZh = budgetStageLabel(effectiveStage);
    if (effectiveStage === 'review') {
      pauseSummary =
        overrunTokens > 0
          ? `本单已用 ${budgetFormatNum(countedUsageTokens)} Token，已超出软上限 ${budgetFormatNum(cfg.softLimitTokens)}（超出 ${budgetFormatNum(overrunTokens)}），已暂停下一次${stageZh}调用`
          : `本单已用 ${budgetFormatNum(countedUsageTokens)} / ${budgetFormatNum(cfg.softLimitTokens)} Token，已达软上限（复核可用余额为 0），已暂停下一次${stageZh}调用`;
    } else if (overrunTokens > 0) {
      pauseSummary = `本单已用 ${budgetFormatNum(countedUsageTokens)} Token，已超出软上限 ${budgetFormatNum(cfg.softLimitTokens)}（超出 ${budgetFormatNum(overrunTokens)}；相对复核预留 ${budgetFormatNum(cfg.reviewReserveTokens)} 差额 ${budgetFormatNum(deficitTokens)}），已暂停下一次${stageZh}调用`;
    } else if (deficitTokens > 0) {
      pauseSummary = `本单已用 ${budgetFormatNum(countedUsageTokens)} Token，扣除复核预留 ${budgetFormatNum(cfg.reviewReserveTokens)} 后余额不足（差额 ${budgetFormatNum(deficitTokens)}），已暂停下一次${stageZh}调用以保护独立复核额度`;
    } else {
      pauseSummary = `本单已用 ${budgetFormatNum(countedUsageTokens)} Token，扣除复核预留 ${budgetFormatNum(cfg.reviewReserveTokens)} 后非复核可用量已为 0，已暂停下一次${stageZh}调用以保留独立复核额度`;
    }
    if (unconfirmedCount > 0) {
      pauseSummary += `（另有 ${unconfirmedCount} 条未确认回执，未计为 0）`;
    }
    nextStep = `如需继续「${pendingSteps.map(budgetStageLabel).join(' → ')}」，请用 autonomy budget-set 或 8206 工作台调整本单预算并保存依据，再由本人确认恢复。`;
  }

  // 独立提取供应商五小时限额信息（不混入单单预算运算）
  let quotaObserved = false;
  let quotaResetAt = '';
  const autoState = loadAutonomyStateDetail(projectId, runId);
  if (autoState?.reasonCode === 'QUOTA_5H' || autoState?.reasonCode === 'QUOTA_EXHAUSTED') quotaObserved = true;
  if (autoState?.reviewQuotaResetAt) {
    quotaObserved = true;
    quotaResetAt = autoState.reviewQuotaResetAt;
  }
  for (const sName of STAGE_NAMES) {
    const sv = manifest.stages[sName];
    if (!sv) continue;
    if (sv.reasonCode === 'QUOTA_5H' || sv.reasonCode === 'QUOTA_EXHAUSTED') quotaObserved = true;
    if (sv.quotaResetAt && !quotaResetAt) {
      quotaObserved = true;
      quotaResetAt = sv.quotaResetAt;
    }
  }
  const ownEvents = scopeRuns.find((r) => r.runId === runId)?.events ?? [];
  for (let i = ownEvents.length - 1; i >= 0; i -= 1) {
    const ev = ownEvents[i]!;
    if (ev.provenance === 'import') continue;
    if (ev.reasonCode === 'QUOTA_5H' || ev.reasonCode === 'QUOTA_EXHAUSTED') {
      quotaObserved = true;
      if (!quotaResetAt) {
        const m = NATIVE_PROBE_RESET_RE.exec(ev.body || '');
        if (m?.[1]) quotaResetAt = m[1].trim().slice(0, 64);
      }
    }
  }
  let providerQuota5h: RunBudgetSnapshot['providerQuota5h'];
  if (!quotaObserved) {
    providerQuota5h = {
      observed: false,
      status: 'NONE',
      resetAt: '',
      summaryText: '供应商五小时限额独立于本单软预算；当前未观测到 5h 限额阻断，未配置时不替用户做充值或切换决定。',
    };
  } else if (quotaResetAt && Number.isFinite(Date.parse(quotaResetAt))) {
    const active = Date.now() < Date.parse(quotaResetAt);
    providerQuota5h = {
      observed: true,
      status: active ? 'ACTIVE' : 'EXPIRED',
      resetAt: quotaResetAt,
      summaryText: active
        ? `供应商五小时限额独立提示：已触发 5h 限额，预计重置时间 ${quotaResetAt}（与本单软上限独立计算）。`
        : `供应商五小时限额独立提示：曾触发 5h 限额，已过记录重置时间 ${quotaResetAt}（与本单软上限独立计算）。`,
    };
  } else {
    providerQuota5h = {
      observed: true,
      status: 'OBSERVED',
      resetAt: quotaResetAt,
      summaryText: '供应商五小时限额独立提示：本单曾观测到 5h 限额回执（与本单软上限独立计算）。',
    };
  }

  return {
    mode: 'offline-receipt-budget',
    projectId,
    runId,
    targetStage: effectiveStage,
    configured,
    scope: configured ? cfg.scope : BUDGET_SCOPE_SINGLE_RUN,
    scopeRunId: configured ? cfg.runId : runId,
    inheritedFromParent: resolved.inheritedFromParent,
    version: configured && !resolved.inheritedFromParent ? cfg.version : 0,
    measuredAt: new Date().toISOString(),
    latestReceiptAt,
    softLimitTokens: softLimit,
    reviewReserveTokens: reviewReserve,
    knownExecutionTokens,
    knownSchedulingTokens,
    countedUsageTokens,
    knownReceiptCount,
    unconfirmedCount,
    unconfirmedRefs,
    completeness: unconfirmedCount > 0 ? 'PARTIAL_UNCONFIRMED' : 'COMPLETE',
    remainingTotalTokens,
    remainingAfterReserveTokens,
    overrunTokens,
    reserveShortfallTokens,
    nonReviewDispatchAllowed,
    reviewDispatchAllowed,
    stageAllowed,
    status,
    statusLabel,
    pendingSteps,
    deficitTokens,
    pauseSummary,
    nextStep,
    accountingBasis: {
      ledgerSource: 'SH-01',
      unit: 'tokens',
      includesExecution: true,
      includesScheduling: includeScheduling,
      includesCache: true,
      includesRetries: true,
      includesShardedReviews: true,
      includesSameRunRevisions: true,
      includesLinkedRevisions: includeLinked,
      dedupRule: 'SH-01 同槽位去重（session+stage / attempt / eventId），复核终态与回执不双计',
      summaryText:
        `沿用 SH-01 账本同一口径（Token）：计入本单执行终态、同单修订、显式重试与分片复核，缓存按 SH-01 回执总计计入（不重复相加）；` +
        `${includeScheduling ? '已计入 Codex 调度用量；' : '不含 Codex 调度用量（单独列示）；'}` +
        `${includeLinked ? '已计入同项目直接关联修订子单。' : '不含其他关联子单（仅当前单生效）。'}`,
    },
    providerQuota5h,
    history: configured ? cfg.history : [],
    notice: BUDGET_SOFT_LIMIT_NOTICE,
  };
}

export function formatBudgetSnapshotLines(snap: RunBudgetSnapshot): string[] {
  const lines: string[] = [];
  lines.push(`离线预算快照（SH-01 口径） project=${snap.projectId}  run=${snap.runId}  状态=${snap.statusLabel}`);
  if (!snap.configured) {
    lines.push('  本单未设置软预算（默认沿用原行为，不继承历史工单或他单额度）。');
  } else {
    lines.push(
      `  软上限=${budgetFormatNum(snap.softLimitTokens!)}  复核预留=${budgetFormatNum(snap.reviewReserveTokens!)}  版本=v${snap.version}  范围=${snap.scope}`,
    );
    lines.push(
      `  已知计入用量=${budgetFormatNum(snap.countedUsageTokens)}（执行 ${budgetFormatNum(snap.knownExecutionTokens)}，调度 ${budgetFormatNum(snap.knownSchedulingTokens)}${snap.accountingBasis.includesScheduling ? '，已计入' : '，未计入'}）`,
    );
    lines.push(
      `  扣除复核预留后可用=${budgetFormatNum(snap.remainingAfterReserveTokens!)}  含预留总剩余=${budgetFormatNum(snap.remainingTotalTokens!)}${snap.overrunTokens > 0 ? `  已知超出=${budgetFormatNum(snap.overrunTokens)}` : ''}`,
    );
  }
  if (snap.unconfirmedCount > 0) {
    lines.push(
      `  未确认回执=${snap.unconfirmedCount} 条（未计为 0：${snap.unconfirmedRefs.join('、') || '见明细'}）`,
    );
  }
  if (snap.pauseSummary) {
    lines.push(`  暂停提示：${snap.pauseSummary}`);
    lines.push(`  待完成步骤：${snap.pendingSteps.map(budgetStageLabel).join(' → ')}`);
    lines.push(`  下一步：${snap.nextStep}`);
  }
  lines.push(`  口径：${snap.accountingBasis.summaryText}`);
  lines.push(`  供应商 5h 限额（独立）：${snap.providerQuota5h.summaryText}`);
  return lines;
}

import { MAX_LS_TREE_BYTES, selectWorkspacePathsFromLsTree } from './workspace-index.mts';

async function collectWorktreePaths(
  gitBin: string,
  record: WorktreeRecord,
  projectId: string,
  manifest: Manifest,
): Promise<string[]> {
  try {
    const res = await gitWorktree(
      gitBin,
      record,
      ['ls-tree', '-r', '-z', '--full-tree', record.baseRevision],
      '',
      MAX_LS_TREE_BYTES,
    );
    let design = '';
    if (latestArtifact(manifest, 'design')) {
      try {
        design = artifactText(projectId, manifest.runId, manifest, 'design');
      } catch {
        design = '';
      }
    }
    const contextText = design ? `${manifest.brief}\n${design}` : manifest.brief;
    return selectWorkspacePathsFromLsTree(res.stdout, contextText, isSensitiveFilePath);
  } catch {
    return [];
  }
}

// 只读复用既有敏感路径判定规则，供工作区路径索引等独立模块使用。
export function isSensitiveWorktreePath(rel: string): boolean {
  return isSensitiveFilePath(rel);
}
