// SH-11 外部工作台备份包：格式常量、路径安全、白名单投影与派生摘要。
// 只用 Node 内置能力；不联网、不启动子进程、不读凭据与原生私有会话。
import { crypto, decodeUtf8Strict, fs, path } from './node.mts';
import { ARTIFACT_FILE_RE, ID_RE, ensureDir, inside, listDirNames } from './store.mts';

export const BACKUP_FORMAT = 'sayhi-external-backup';
export const BACKUP_FORMAT_VERSION = 1;
export const TOOL_NAME = 'sayhi-agent-cli/backup.mts';
export const MAX_ENTRY_BYTES = 2 * 1024 * 1024;
export const MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
export const EVENT_FILE_RE = /^[a-f0-9]{32}\.json$/;
export const DECISION_FILE_RE = /^[a-f0-9]{64}\.json$/;
export const SHA256_RE = /^[a-f0-9]{64}$/;
export const MANIFEST_FILE = 'manifest.json';

export const ENTRY_KINDS = ['ticket', 'event', 'artifact', 'decision', 'archive', 'autonomy', 'revision'] as const;
export type EntryKind = (typeof ENTRY_KINDS)[number];
export type RelationType = 'parent-run' | 'artifact' | 'patch' | 'review';
export type AutonomyWhich = 'request' | 'state';

export type BackupEntry = {
  kind: EntryKind;
  id: string;
  path: string;
  bytes: number;
  sha256: string;
  projectId: string;
  runId: string;
};

export type BackupRelation = { from: string; to: string; type: RelationType };
export type BackupExternalRef = { from: string; ref: string; type: RelationType };

export type ApprovalSummary = {
  decisionId: string;
  decision: string;
  patchSha256: string;
  reviewSha256: string;
  createdAt: string;
};

export type RunSummary = {
  projectId: string;
  runId: string;
  events: number;
  artifacts: number;
  decisions: number;
  archives: number;
  autonomy: number;
  revisions: number;
  usageEvents: number;
  knownUsageEvents: number;
  unknownUsageEvents: number;
  stageKnown: string[];
  stageUnknown: string[];
  approvals: ApprovalSummary[];
};

export type SkippedGroup = { reason: string; count: number };

export type BackupManifest = {
  format: string;
  formatVersion: number;
  createdAt: string;
  tool: { name: string; version: number };
  scope: { projectId: string; runIds: string[] };
  counts: Record<string, number>;
  entries: BackupEntry[];
  relations: BackupRelation[];
  externalRefs: BackupExternalRef[];
  runs: RunSummary[];
  skipped: SkippedGroup[];
  digest: string;
};

export type BundleRecord = { id: string; projectId: string; runId: string; data: Record<string, unknown> };
export type BundleArtifact = { id: string; projectId: string; runId: string; file: string; sha256: string };
export type Bundle = {
  tickets: BundleRecord[];
  events: BundleRecord[];
  artifacts: BundleArtifact[];
  decisions: BundleRecord[];
  archives: BundleRecord[];
  autonomy: BundleRecord[];
  revisions: BundleRecord[];
};

// ---------- 基础工具 ----------

export function isObj(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

export function str(v: unknown): string {
  return typeof v === 'string' ? v : '';
}

export function numOr(v: unknown, fallback: number): number {
  return typeof v === 'number' && Number.isFinite(v) ? v : fallback;
}

export function sha256Hex(data: string | Uint8Array): string {
  return crypto.createHash('sha256').update(data).digest('hex');
}

// 键排序的确定性序列化：清单摘要与比较都以它为准。
export function canonicalJson(value: unknown): string {
  if (value === null || typeof value !== 'object') return JSON.stringify(value) ?? 'null';
  if (Array.isArray(value)) return '[' + value.map((item) => canonicalJson(item)).join(',') + ']';
  const obj = value as Record<string, unknown>;
  const keys = Object.keys(obj)
    .filter((k) => obj[k] !== undefined)
    .sort();
  return '{' + keys.map((k) => JSON.stringify(k) + ':' + canonicalJson(obj[k])).join(',') + '}';
}

export function manifestDigest(manifest: BackupManifest): string {
  const rest: Record<string, unknown> = { ...(manifest as unknown as Record<string, unknown>) };
  delete rest.digest;
  return sha256Hex(canonicalJson(rest));
}

export function stableText(value: unknown): string {
  return JSON.stringify(value, null, 2) + '\n';
}

// ---------- 路径安全 ----------

export function isSafeRelativePath(rel: string): boolean {
  if (!rel || rel.length > 512) return false;
  if (rel.includes('\\') || rel.includes('\0')) return false;
  if (/[\u0000-\u001f]/.test(rel)) return false;
  if (path.isAbsolute(rel)) return false;
  const segments = rel.split('/');
  return segments.every((s) => s !== '' && s !== '.' && s !== '..');
}

// 解析到 root 之内的绝对路径；越界、绝对路径或 .. 一律拒绝。
export function resolveInside(root: string, rel: string): string | undefined {
  if (!isSafeRelativePath(rel)) return undefined;
  const abs = path.resolve(root, rel);
  if (!inside(root, abs) || abs === root) return undefined;
  return abs;
}

export function isRegularFile(file: string): boolean {
  try {
    const st = fs.lstatSync(file);
    return !st.isSymbolicLink() && st.isFile();
  } catch {
    return false;
  }
}

function errCode(e: unknown): string {
  if (typeof e !== 'object' || e === null) return '';
  const code = (e as { code?: unknown }).code;
  return typeof code === 'string' ? code : '';
}

// 可选来源单据：只有路径不存在才算“该单据不存在”；
// 存在但是软链接、目录或无法检查时直接失败，绝不静默跳过（macOS 别名是普通文件，读取时会按损坏失败）。
export function sourceFilePresent(file: string): boolean {
  const abs = path.resolve(file);
  let st: { isSymbolicLink(): boolean; isFile(): boolean };
  try {
    st = fs.lstatSync(abs);
  } catch (e) {
    if (errCode(e) === 'ENOENT') return false;
    throw new Error(`来源路径无法检查：${abs}`);
  }
  if (st.isSymbolicLink() || !st.isFile()) throw new Error(`来源不是普通文件：${abs}`);
  return true;
}

function isExistingSourceDir(abs: string): boolean {
  let st: { isSymbolicLink(): boolean; isDirectory(): boolean };
  try {
    st = fs.lstatSync(abs);
  } catch (e) {
    if (errCode(e) === 'ENOENT') return false;
    throw new Error(`源目录无法检查：${abs}`);
  }
  if (st.isSymbolicLink() || !st.isDirectory()) throw new Error(`源目录不是普通目录：${abs}`);
  return true;
}

// 受控源目录枚举：不存在返回 undefined；是软链接、不是目录或不可读时直接失败，绝不静默当成空目录。
export function listSourceDir(dir: string): string[] | undefined {
  const abs = path.resolve(dir);
  if (!isExistingSourceDir(abs)) return undefined;
  try {
    return fs.readdirSync(abs);
  } catch {
    throw new Error(`源目录不可读：${abs}`);
  }
}

// 逐级检查受控源根目录及其父链：任一受控目录缺失返回 undefined，为软链接、非目录或不可查时直接失败。
function walkSourceParents(root: string, parentSegments: readonly string[]): string | undefined {
  let cur = path.resolve(root);
  if (!isExistingSourceDir(cur)) return undefined;
  for (const seg of parentSegments) {
    cur = path.join(cur, seg);
    if (!isExistingSourceDir(cur)) return undefined;
  }
  return cur;
}

export function listSourceDirUnder(root: string, segments: readonly string[]): string[] | undefined {
  if (segments.length === 0) return listSourceDir(root);
  const parent = walkSourceParents(root, segments.slice(0, -1));
  if (parent === undefined) return undefined;
  return listSourceDir(path.join(parent, segments[segments.length - 1]));
}

export function sourceFilePresentUnder(root: string, segments: readonly string[]): boolean {
  if (segments.length === 0) return false;
  const parent = walkSourceParents(root, segments.slice(0, -1));
  if (parent === undefined) return false;
  return sourceFilePresent(path.join(parent, segments[segments.length - 1]));
}

// 检查 root 本身及之下相对路径各段是否存在软链接：存在时拒绝跟随读取。
export function hasSymlinkSegment(root: string, rel: string): boolean {
  let cur = path.resolve(root);
  try {
    if (fs.lstatSync(cur).isSymbolicLink()) return true;
  } catch {
    return false;
  }
  for (const seg of rel.split('/')) {
    cur = path.join(cur, seg);
    try {
      const st = fs.lstatSync(cur);
      if (st.isSymbolicLink()) return true;
    } catch {
      return false;
    }
  }
  return false;
}

// 解析真实位置：向上找到最近已存在的祖先并 realpath，再接上尚未创建的层级。
// 祖先是软链接（含 macOS 系统别名）时按真实指向比较；悬空软链接直接拒绝，不能绕过隔离判断。
export function resolveRealPath(target: string): string {
  const abs = path.resolve(target);
  let current = abs;
  const tail: string[] = [];
  for (;;) {
    try {
      const real = fs.realpathSync(current);
      return tail.length > 0 ? path.join(real, ...tail.reverse()) : real;
    } catch (e) {
      if (errCode(e) !== 'ENOENT') throw new Error(`无法解析路径：${current}`);
      let missing = false;
      try {
        fs.lstatSync(current);
      } catch (le) {
        if (errCode(le) === 'ENOENT') missing = true;
        else throw new Error(`无法解析路径：${current}`);
      }
      if (!missing) throw new Error(`路径包含悬空或不可解析的软链接：${current}`);
      const parent = path.dirname(current);
      if (parent === current) return abs;
      tail.push(path.basename(current));
      current = parent;
    }
  }
}

// 两个目录只要互相包含或相等即视为未隔离（双向判断）。
export function pathsOverlap(a: string, b: string): boolean {
  return inside(a, b) || inside(b, a);
}

// 统一校验导出/恢复目标：必须是绝对路径、全新空白普通目录，且按真实路径与受保护目录双向隔离。
export function assertFreshIsolatedDir(
  flag: string,
  dir: string,
  isolatedFrom: readonly { label: string; dir: string }[],
): string {
  if (!path.isAbsolute(dir)) throw new Error(`${flag} 必须是绝对路径`);
  const abs = path.resolve(dir);
  let exists = false;
  try {
    const st = fs.lstatSync(abs);
    if (st.isSymbolicLink() || !st.isDirectory()) throw new Error(`${flag} 已存在且不是普通目录，拒绝写入`);
    exists = true;
  } catch (e) {
    if (e instanceof Error && e.message.startsWith(flag)) throw e;
    if (errCode(e) !== 'ENOENT') throw new Error(`${flag} 路径不可检查，拒绝写入`);
  }
  if (exists) {
    let names: string[];
    try {
      names = fs.readdirSync(abs);
    } catch {
      throw new Error(`${flag} 目录不可读，拒绝写入`);
    }
    if (names.length > 0) throw new Error(`${flag} 目录非空，拒绝覆盖`);
  }
  const realDir = resolveRealPath(abs);
  for (const item of isolatedFrom) {
    if (pathsOverlap(realDir, resolveRealPath(item.dir))) {
      throw new Error(`${flag} 必须与${item.label}互相隔离`);
    }
  }
  return abs;
}

export type ReadResult = { ok: true; bytes: Uint8Array } | { ok: false; reason: 'missing' | 'unreadable' };

// 只读普通文件：不跟随软链接，区分不存在与权限/类型错误，超限即视为不可读。
export function readFileBytes(file: string, maxBytes = MAX_ENTRY_BYTES): ReadResult {
  const abs = path.resolve(file);
  let st: { isSymbolicLink(): boolean; isFile(): boolean; size: number };
  try {
    st = fs.lstatSync(abs);
  } catch (e) {
    return { ok: false, reason: errCode(e) === 'ENOENT' ? 'missing' : 'unreadable' };
  }
  if (st.isSymbolicLink() || !st.isFile() || st.size > maxBytes) return { ok: false, reason: 'unreadable' };
  try {
    return { ok: true, bytes: fs.readFileSync(abs) };
  } catch {
    return { ok: false, reason: 'unreadable' };
  }
}

export type JsonResult =
  | { ok: true; value: Record<string, unknown> }
  | { ok: false; reason: 'missing' | 'unreadable' | 'invalid' };

export function readJsonObject(file: string, maxBytes = MAX_ENTRY_BYTES): JsonResult {
  const read = readFileBytes(file, maxBytes);
  if (!read.ok) return read;
  const text = decodeUtf8Strict(read.bytes);
  if (text === undefined) return { ok: false, reason: 'invalid' };
  try {
    const parsed: unknown = JSON.parse(text);
    return isObj(parsed) ? { ok: true, value: parsed } : { ok: false, reason: 'invalid' };
  } catch {
    return { ok: false, reason: 'invalid' };
  }
}

const writeBytes = fs.writeSync as unknown as (fd: number, data: Uint8Array) => number;

function writeAll(fd: number, data: string | Uint8Array): void {
  if (typeof data === 'string') {
    fs.writeSync(fd, data);
    return;
  }
  let offset = 0;
  while (offset < data.length) {
    const written = writeBytes(fd, data.subarray(offset));
    if (!Number.isInteger(written) || written <= 0) throw new Error('写入失败');
    offset += written;
  }
}

// 独占创建：已存在即失败，绝不覆盖；文件权限 0600，不带可执行位。
export function writeNewFile(file: string, data: string | Uint8Array): void {
  ensureDir(path.dirname(file));
  const fd = fs.openSync(file, 'wx', 0o600);
  try {
    writeAll(fd, data);
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  try {
    fs.chmodSync(file, 0o600);
  } catch {
    // 某些文件系统不支持改权限，忽略
  }
}

export { listDirNames, ID_RE, ARTIFACT_FILE_RE };

// ---------- 条目身份与包内路径 ----------

export function ticketId(projectId: string, runId: string): string {
  return `ticket:${projectId}/${runId}`;
}
export function eventEntryId(projectId: string, runId: string, eventId: string): string {
  return `event:${projectId}/${runId}/${eventId}`;
}
export function artifactEntryId(projectId: string, runId: string, file: string): string {
  return `artifact:${projectId}/${runId}/${file}`;
}
export function decisionEntryId(projectId: string, runId: string, decisionId: string): string {
  return `decision:${projectId}/${runId}/${decisionId}`;
}
export function archiveEntryId(projectId: string, runId: string): string {
  return `archive:${projectId}/${runId}`;
}
export function autonomyEntryId(projectId: string, runId: string, which: AutonomyWhich): string {
  return `autonomy-${which}:${projectId}/${runId}`;
}
export function revisionEntryId(projectId: string, runId: string): string {
  return `revision:${projectId}/${runId}`;
}

export function ticketPath(projectId: string, runId: string): string {
  return `tickets/${projectId}/${runId}/ticket.json`;
}
export function eventPath(projectId: string, runId: string, eventId: string): string {
  return `tickets/${projectId}/${runId}/events/${eventId}.json`;
}
export function artifactEntryPath(projectId: string, runId: string, file: string): string {
  return `tickets/${projectId}/${runId}/artifacts/${file}`;
}
export function decisionPath(projectId: string, runId: string, decisionId: string): string {
  return `tickets/${projectId}/${runId}/decisions/${decisionId}.json`;
}
export function archivePath(projectId: string, runId: string): string {
  return `tickets/${projectId}/${runId}/archive.json`;
}
export function autonomyPath(projectId: string, runId: string, which: AutonomyWhich): string {
  return `tickets/${projectId}/${runId}/autonomy-${which}.json`;
}
export function revisionPath(projectId: string, runId: string): string {
  return `tickets/${projectId}/${runId}/revision-handoff.json`;
}

// ---------- 白名单投影：未登记字段一律丢弃 ----------

export function tokensOf(raw: unknown): Record<string, unknown> {
  const out: Record<string, unknown> = {
    known: false,
    total: 0,
    input: 0,
    output: 0,
    cacheRead: 0,
    cacheCreation: 0,
    cacheIncluded: false,
    note: '',
  };
  if (!isObj(raw)) {
    out.note = '源记录缺用量字段';
    return out;
  }
  let valid = raw.known === true;
  // 仅显式标记的部分回执允许明细为 null，总计仍必须是非负安全整数。
  const partial = raw.breakdownStatus === 'MISSING' || raw.breakdownStatus === 'CONFLICT';
  if (partial) out.breakdownStatus = raw.breakdownStatus;
  for (const key of ['total', 'input', 'output', 'cacheRead', 'cacheCreation']) {
    const n = raw[key];
    if (partial && key !== 'total') out[key] = null;
    else if (typeof n === 'number' && Number.isSafeInteger(n) && n >= 0) out[key] = n;
    else valid = false;
  }
  out.known = valid;
  out.cacheIncluded = raw.cacheIncluded === true;
  out.note = str(raw.note);
  if (!valid && out.note === '') out.note = '用量未知';
  return out;
}

export function pickFields(
  raw: Record<string, unknown>,
  scalars: readonly string[],
  stringArrays: readonly string[] = [],
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const key of scalars) {
    const v = raw[key];
    if (v === null || typeof v === 'string' || typeof v === 'boolean') out[key] = v;
    else if (typeof v === 'number' && Number.isFinite(v)) out[key] = v;
  }
  for (const key of stringArrays) {
    const v = raw[key];
    if (Array.isArray(v)) out[key] = v.filter((item): item is string => typeof item === 'string');
  }
  return out;
}

const STAGE_SCALARS = [
  'status',
  'attemptId',
  'client',
  'model',
  'sessionId',
  'startedAt',
  'endedAt',
  'exitCode',
  'terminal',
  'reason',
  'reasonCode',
  'quotaResetAt',
  'patchSha256',
] as const;

const ARTIFACT_REF_KEYS = ['kind', 'sha256', 'file', 'stage', 'label', 'bytes', 'createdAt'] as const;

export function projectStage(raw: unknown): Record<string, unknown> {
  if (!isObj(raw)) return { status: 'unknown', tokens: tokensOf(undefined) };
  const stage = pickFields(raw, STAGE_SCALARS);
  stage.exitCode = typeof raw.exitCode === 'number' && Number.isFinite(raw.exitCode) ? raw.exitCode : null;
  const evidence = isObj(raw.evidence)
    ? pickFields(raw.evidence, ['code', 'executedTools', 'hasSideEffects', 'terminalStatus', 'model', 'sessionId'], [
        'deniedTools',
      ])
    : undefined;
  if (evidence) stage.evidence = evidence;
  stage.tokens = tokensOf(raw.tokens);
  return stage;
}

export function projectArtifactRef(raw: unknown): Record<string, unknown> | undefined {
  if (!isObj(raw)) return undefined;
  const ref = pickFields(raw, ARTIFACT_REF_KEYS);
  if (!SHA256_RE.test(str(ref.sha256)) || !ARTIFACT_FILE_RE.test(str(ref.file))) return undefined;
  if (str(ref.file).slice(0, 64) !== str(ref.sha256)) return undefined;
  return ref;
}

export function projectTicket(raw: Record<string, unknown>): Record<string, unknown> {
  const stages: Record<string, unknown> = {};
  if (isObj(raw.stages)) {
    for (const name of Object.keys(raw.stages).sort()) stages[name] = projectStage(raw.stages[name]);
  }
  const artifacts: Record<string, unknown>[] = [];
  if (Array.isArray(raw.artifacts)) {
    for (const item of raw.artifacts) {
      const ref = projectArtifactRef(item);
      if (ref) artifacts.push(ref);
    }
  }
  const ticket: Record<string, unknown> = {
    version: numOr(raw.version, 0),
    namespace: str(raw.namespace),
    projectId: str(raw.projectId),
    runId: str(raw.runId),
    title: str(raw.title),
    brief: str(raw.brief),
    state: str(raw.state),
    currentStage: str(raw.currentStage),
    createdAt: str(raw.createdAt),
    updatedAt: str(raw.updatedAt),
    activeAttemptId: str(raw.activeAttemptId),
    attemptSeq: numOr(raw.attemptSeq, 0),
    stages,
    artifacts,
  };
  const parent = str(raw.parentRunId);
  if (parent) ticket.parentRunId = parent;
  return ticket;
}

const EVENT_SCALARS = [
  'version',
  'namespace',
  'eventId',
  'time',
  'receivedAt',
  'projectId',
  'runId',
  'attemptId',
  'agent',
  'stage',
  'type',
  'title',
  'body',
  'model',
  'sessionId',
  'nativeSession',
  'provenance',
  'source',
  'nativeId',
  'reasonCode',
  'dedupKey',
] as const;

export function projectEvent(raw: Record<string, unknown>): Record<string, unknown> {
  const event = pickFields(raw, EVENT_SCALARS);
  if (isObj(raw.evidence)) {
    event.evidence = pickFields(raw.evidence, ['code', 'executedTools', 'hasSideEffects', 'terminalStatus', 'model', 'sessionId'], [
      'deniedTools',
    ]);
  }
  event.tokens = tokensOf(raw.tokens);
  return event;
}

const DECISION_SCALARS = [
  'version',
  'decisionId',
  'projectId',
  'runId',
  'decision',
  'note',
  'patchSha256',
  'reviewSha256',
  'createdAt',
] as const;

export function projectDecision(raw: Record<string, unknown>): Record<string, unknown> {
  return pickFields(raw, DECISION_SCALARS);
}

const ARCHIVE_SCALARS = [
  'schemaVersion',
  'projectId',
  'runId',
  'stateVersion',
  'originalBucket',
  'originalStatus',
  'reason',
  'archivedAt',
] as const;

export function projectArchive(raw: Record<string, unknown>): Record<string, unknown> {
  return pickFields(raw, ARCHIVE_SCALARS);
}

const AUTONOMY_REQUEST_SCALARS = [
  'version',
  'projectId',
  'runId',
  'confirmRetry',
  'pauseId',
  'retryStage',
  'expectedAttemptNo',
  'expectedAttemptId',
  'idempotencyKey',
  'createdAt',
] as const;

const AUTONOMY_STATE_SCALARS = [
  'version',
  'projectId',
  'runId',
  'status',
  'pauseId',
  'pausedAt',
  'route',
  'waitingOn',
  'confirmRetry',
  'retryStage',
  'lastConsumedPauseId',
  'lastRequestCreatedAt',
  'reviewQuotaResetAt',
  'reasonCode',
  'designReadDeniedRetries',
  'designReadDeniedAttemptId',
  'designReadDeniedSessionId',
  'designReadDeniedRecheckStatus',
  'designReadDeniedRecheckAttemptId',
  'designReadDeniedRecheckTargetAttemptId',
  'createdAt',
  'updatedAt',
] as const;

// 自主记录只保留标量白名单：进程号、路径与嵌套调度对象一律不入包。
export function projectAutonomy(raw: Record<string, unknown>, which: AutonomyWhich): Record<string, unknown> {
  if (which === 'request') return pickFields(raw, AUTONOMY_REQUEST_SCALARS);
  const state = pickFields(raw, AUTONOMY_STATE_SCALARS);
  const launch = isObj(raw.launch) ? raw.launch : {};
  state.launchAction = str(launch.action);
  state.launchStage = str(launch.stage);
  state.launchAttemptId = str(launch.attemptId);
  state.launchInFlight = launch.inFlight === true;
  state.launchExited = launch.exited === true;
  return state;
}

const REVISION_SCALARS = [
  'version',
  'projectId',
  'runId',
  'round',
  'baseline',
  'previousPatchSha256',
  'previousReviewSha256',
  'handoffDigest',
  'createdAt',
] as const;

export function projectRevision(raw: Record<string, unknown>): Record<string, unknown> {
  return pickFields(raw, REVISION_SCALARS);
}

// ---------- 派生摘要：导出、校验、恢复共用同一套计算 ----------

function tokensKnown(data: Record<string, unknown>): boolean {
  return isObj(data.tokens) && data.tokens.known === true;
}

function runKey(projectId: string, runId: string): string {
  return `${projectId}/${runId}`;
}

export function summarizeRuns(bundle: Bundle): RunSummary[] {
  const order: string[] = [];
  const byRun = new Map<string, RunSummary>();
  const ensure = (projectId: string, runId: string): RunSummary => {
    const key = runKey(projectId, runId);
    let summary = byRun.get(key);
    if (!summary) {
      summary = {
        projectId,
        runId,
        events: 0,
        artifacts: 0,
        decisions: 0,
        archives: 0,
        autonomy: 0,
        revisions: 0,
        usageEvents: 0,
        knownUsageEvents: 0,
        unknownUsageEvents: 0,
        stageKnown: [],
        stageUnknown: [],
        approvals: [],
      };
      byRun.set(key, summary);
      order.push(key);
    }
    return summary;
  };

  for (const ticket of bundle.tickets) {
    const summary = ensure(ticket.projectId, ticket.runId);
    const stages = isObj(ticket.data.stages) ? ticket.data.stages : {};
    for (const name of Object.keys(stages).sort()) {
      const stage = stages[name];
      const known = isObj(stage) && tokensKnown(stage);
      if (known) summary.stageKnown.push(name);
      else summary.stageUnknown.push(name);
    }
  }
  for (const event of bundle.events) {
    const summary = ensure(event.projectId, event.runId);
    summary.events += 1;
    if (str(event.data.type) === 'usage') summary.usageEvents += 1;
    if (tokensKnown(event.data)) summary.knownUsageEvents += 1;
    else summary.unknownUsageEvents += 1;
  }
  for (const artifact of bundle.artifacts) ensure(artifact.projectId, artifact.runId).artifacts += 1;
  for (const archive of bundle.archives) ensure(archive.projectId, archive.runId).archives += 1;
  for (const autonomy of bundle.autonomy) ensure(autonomy.projectId, autonomy.runId).autonomy += 1;
  for (const revision of bundle.revisions) ensure(revision.projectId, revision.runId).revisions += 1;
  for (const decision of bundle.decisions) {
    const summary = ensure(decision.projectId, decision.runId);
    summary.decisions += 1;
    summary.approvals.push({
      decisionId: str(decision.data.decisionId),
      decision: str(decision.data.decision),
      patchSha256: str(decision.data.patchSha256),
      reviewSha256: str(decision.data.reviewSha256),
      createdAt: str(decision.data.createdAt),
    });
  }
  for (const summary of byRun.values()) {
    summary.approvals.sort((a, b) => (a.decisionId < b.decisionId ? -1 : a.decisionId > b.decisionId ? 1 : 0));
  }
  return order.sort().map((key) => byRun.get(key)!);
}

export type DerivedRelations = { relations: BackupRelation[]; externalRefs: BackupExternalRef[] };

export function deriveRelations(bundle: Bundle): DerivedRelations {
  const ticketIds = new Set(bundle.tickets.map((t) => t.id));
  const artifactIds = new Set(bundle.artifacts.map((a) => a.id));
  // 同一摘要可能有多个扩展名的产物：先按引用类型匹配扩展名，再按编号取最小，
  // 使导出（按登记顺序）与校验（按条目顺序）得到同一结果。
  const artifactBySha = new Map<string, string[]>();
  for (const artifact of bundle.artifacts) {
    const key = `${runKey(artifact.projectId, artifact.runId)}/${artifact.sha256}`;
    const list = artifactBySha.get(key);
    if (list) list.push(artifact.id);
    else artifactBySha.set(key, [artifact.id]);
  }
  for (const list of artifactBySha.values()) list.sort();
  const relations: BackupRelation[] = [];
  const externalRefs: BackupExternalRef[] = [];

  const link = (from: string, projectId: string, runId: string, type: RelationType, target: string): void => {
    if (!target) return;
    const inPackage = type === 'parent-run' ? ticketIds.has(target) : artifactIds.has(target);
    if (inPackage) relations.push({ from, to: target, type });
    else externalRefs.push({ from, ref: target, type });
  };
  const linkSha = (from: string, projectId: string, runId: string, type: RelationType, sha: string): void => {
    if (!SHA256_RE.test(sha)) return;
    const candidates = artifactBySha.get(`${runKey(projectId, runId)}/${sha}`) ?? [];
    const wanted = type === 'patch' ? '.diff' : type === 'review' ? '.md' : '';
    const artifactId = (wanted ? candidates.find((id) => id.endsWith(wanted)) : undefined) ?? candidates[0];
    if (artifactId) relations.push({ from, to: artifactId, type });
    else externalRefs.push({ from, ref: `${type}:${projectId}/${runId}/${sha}`, type });
  };

  for (const ticket of bundle.tickets) {
    const parent = str(ticket.data.parentRunId);
    if (parent) link(ticket.id, ticket.projectId, ticket.runId, 'parent-run', ticketId(ticket.projectId, parent));
    const refs = Array.isArray(ticket.data.artifacts) ? ticket.data.artifacts : [];
    for (const ref of refs) {
      if (!isObj(ref)) continue;
      const file = str(ref.file);
      if (!ARTIFACT_FILE_RE.test(file)) continue;
      const target = artifactEntryId(ticket.projectId, ticket.runId, file);
      if (artifactIds.has(target)) relations.push({ from: ticket.id, to: target, type: 'artifact' });
      else externalRefs.push({ from: ticket.id, ref: target, type: 'artifact' });
    }
    const stages = isObj(ticket.data.stages) ? ticket.data.stages : {};
    for (const name of Object.keys(stages).sort()) {
      const stage = stages[name];
      if (isObj(stage)) linkSha(ticket.id, ticket.projectId, ticket.runId, 'patch', str(stage.patchSha256));
    }
  }
  for (const decision of bundle.decisions) {
    linkSha(decision.id, decision.projectId, decision.runId, 'patch', str(decision.data.patchSha256));
    linkSha(decision.id, decision.projectId, decision.runId, 'review', str(decision.data.reviewSha256));
  }
  for (const revision of bundle.revisions) {
    linkSha(revision.id, revision.projectId, revision.runId, 'patch', str(revision.data.previousPatchSha256));
    linkSha(revision.id, revision.projectId, revision.runId, 'review', str(revision.data.previousReviewSha256));
  }

  const sortKey = (r: { from: string; type: string; to?: string; ref?: string }): string =>
    `${r.from}\u0000${r.type}\u0000${r.to ?? r.ref ?? ''}`;
  relations.sort((a, b) => (sortKey(a) < sortKey(b) ? -1 : sortKey(a) > sortKey(b) ? 1 : 0));
  externalRefs.sort((a, b) => (sortKey(a) < sortKey(b) ? -1 : sortKey(a) > sortKey(b) ? 1 : 0));
  return { relations, externalRefs };
}

export function countEntries(bundle: Bundle): Record<string, number> {
  return {
    ticket: bundle.tickets.length,
    event: bundle.events.length,
    artifact: bundle.artifacts.length,
    decision: bundle.decisions.length,
    archive: bundle.archives.length,
    autonomy: bundle.autonomy.length,
    revision: bundle.revisions.length,
  };
}
