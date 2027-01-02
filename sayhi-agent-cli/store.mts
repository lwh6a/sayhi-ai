// 存储层：私有目录、原子写、事件与产物、显式绑定、Hook 目标解析。
// 只写本模块自己的文件；decisions/ 由 Hub 写，本模块只读。
import { crypto, fs, os, path, proc, utf8Bytes } from './node.mts';

export const VERSION = 1;
export const NAMESPACE = 'external';
export const STAGE_NAMES: readonly string[] = ['design', 'develop', 'review'];
export const ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
export const UUID_RE = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
export const ARTIFACT_FILE_RE = /^[a-f0-9]{64}\.(diff|json|md)$/;
export const MAX_TEXT = 4000;
export const MAX_ARTIFACT_BYTES = 2 * 1024 * 1024;
export const MAX_PROMPT_BYTES = 256 * 1024;

export type Tokens = {
  known: boolean;
  total: number;
  input: number | null;
  output: number | null;
  cacheRead: number | null;
  cacheCreation: number | null;
  cacheIncluded: boolean;
  breakdownStatus?: 'MISSING' | 'CONFLICT';
  note: string;
};

export function unknownTokens(note = '用量未知'): Tokens {
  return { known: false, total: 0, input: 0, output: 0, cacheRead: 0, cacheCreation: 0, cacheIncluded: false, note };
}

export function knownTokens(p: {
  input?: number;
  output?: number;
  cacheRead?: number;
  cacheCreation?: number;
  total?: number;
  cacheIncluded: boolean;
  note: string;
}): Tokens {
  const input = p.input ?? 0;
  const output = p.output ?? 0;
  const cacheRead = p.cacheRead ?? 0;
  const cacheCreation = p.cacheCreation ?? 0;
  const valid = (n: number) => Number.isSafeInteger(n) && n >= 0;
  const values = [input, output, cacheRead, cacheCreation];
  if (p.total !== undefined) values.push(p.total);
  if (!values.every(valid)) return unknownTokens(p.note);
  const total = p.total ?? input + output + (p.cacheIncluded ? 0 : cacheRead + cacheCreation);
  if (!valid(total)) return unknownTokens(p.note);
  return { known: true, total, input, output, cacheRead, cacheCreation, cacheIncluded: p.cacheIncluded, note: p.note };
}

export type Provenance = 'live' | 'hook' | 'import';

export type RecoveryCategory =
  | 'TERMINAL_SUCCESS'
  | 'TERMINAL_FAILED'
  | 'REJECTED'
  | 'AUTH_ERROR'
  | 'QUOTA_EXHAUSTED'
  | 'NOT_SENT_CONFIRMED'
  | 'DISPATCHED_NO_TERMINAL';

export type DenialEvidence = {
  code: 'READ_ONLY_TOOL_DENIED';
  deniedTools: string[];
  executedTools: number;
  hasSideEffects: boolean;
  terminalStatus: string;
  model: string;
  sessionId: string;
};

export type EventRecord = {
  version: number;
  namespace: string;
  eventId: string;
  time: string;
  receivedAt: string;
  projectId: string;
  runId: string;
  attemptId: string;
  agent: string;
  stage: string;
  type: string;
  title: string;
  body: string;
  model: string;
  tokens: Tokens;
  sessionId: string;
  nativeSession: boolean;
  provenance: Provenance;
  source: string;
  nativeId: string;
  reasonCode?: string;
  evidence?: DenialEvidence;
  dedupKey: string;
};

export type StageState = {
  status: 'pending' | 'running' | 'done' | 'failed' | 'interrupted';
  attemptId: string;
  client: string;
  model: string;
  sessionId: string;
  startedAt: string;
  endedAt: string;
  exitCode: number | null;
  terminal: string;
  reason: string;
  reasonCode?: string;
  quotaResetAt?: string;
  evidence?: DenialEvidence;
  patchSha256?: string;
  tokens: Tokens;
};

export type ArtifactKind = 'design' | 'patch' | 'summary' | 'review' | 'receipt';

export type Artifact = {
  kind: ArtifactKind;
  sha256: string;
  file: string;
  stage: string;
  label: string;
  bytes: number;
  createdAt: string;
};

// 只保留可公开比较的派发参数，原始指令、执行路径与会话凭据不进入快照。
export type AttemptConfig = {
  attemptId: string;
  ordinal: number;
  startedAt: string;
  previousAttemptId: string;
  trigger: string;
  baseline: string;
  configVersion: string;
  patchSha256?: string;
  role: string;
  client: string;
  model: string;
  permissions: string;
  quotaPolicy: boolean;
  split: boolean;
};

export function snapshotModel(model: string): string {
  if (model.length > 96 || /\s/.test(model)) return '';
  const safe = /^(?:gemini-\d+(?:\.\d+)?(?:-(?:neon|carbon|flash|pro|preview))?|(?:minimax\/)?MiniMax-M\d+(?:\.\d+)?|(?:gpt-|kimi-k|glm-?|qwen|deepseek-v)\d+(?:[.-]\d+)?|claude-(?:opus|sonnet|haiku)-\d+(?:[.-]\d+)?|doubao-seed-evolving)(?:-(?:codex|pro|fast|thinking|flash|plus|medium|low|xhigh|high|max|preview|\d{2,8})){0,6}$/i;
  return safe.test(model) ? model : '';
}

export type Manifest = {
  version: number;
  namespace: string;
  projectId: string;
  runId: string;
  /** 可选同项目主任务；历史清单缺省时仍是独立 run。 */
  parentRunId?: string;
  title: string;
  brief: string;
  state: string;
  currentStage: string;
  createdAt: string;
  updatedAt: string;
  activeAttemptId: string;
  attemptSeq: number;
  attemptConfigs?: AttemptConfig[];
  reportedModels?: Record<string, string>;
  pid: number;
  stages: Record<string, StageState>;
  artifacts: Artifact[];
};

export type ProjectRecord = {
  version: number;
  projectId: string;
  root: string;
  // 用户显式登记的迁移入口：仅用于 Hook 祖先关系，不作为执行目录。
  rootAlias?: string;
  name: string;
  externalId: string;
  createdAt: string;
  historical?: boolean;
  archived?: boolean;
  readOnly?: boolean;
};

export type SessionBinding = {
  version: number;
  sessionId: string;
  projectId: string;
  runId: string;
  cwd: string;
  createdAt: string;
};

export type ProjectBinding = {
  version: number;
  projectId: string;
  runId: string;
  createdAt: string;
};

export type Decision = {
  version: number;
  decisionId: string;
  projectId: string;
  runId: string;
  decision: string;
  note: string;
  patchSha256: string;
  reviewSha256: string;
  createdAt: string;
};

export type HookUsage = {
  total_tokens?: number;
  input_tokens?: number;
  cached_input_tokens?: number;
  output_tokens?: number;
};

export type HookInput = {
  session_id?: string;
  cwd?: string;
  turn_id?: string;
  hook_event_name?: string;
  tool_name?: string;
  tool_use_id?: string;
  model?: string;
  request_id?: string;
  attempt_number?: number;
  response_id?: string;
  status?: string;
  token_usage?: HookUsage | null;
};

let homeOverride = '';

// 显式数据目录（Hook 由 --data-dir 传入），不依赖当前窗口继承的环境变量。
export function setHomeOverride(dir: string): void {
  homeOverride = dir && dir.trim() ? path.resolve(dir.trim()) : '';
}

export function homeRoot(): string {
  if (homeOverride) return homeOverride;
  // 与 Hub 共用同一环境变量 SAYHI_EXTERNAL_DIR；SAYHI_AGENT_HOME 仅作旧数据兼容。
  const shared = proc.env.SAYHI_EXTERNAL_DIR;
  if (shared && shared.trim()) return path.resolve(shared.trim());
  const custom = proc.env.SAYHI_AGENT_HOME;
  if (custom && custom.trim()) return path.resolve(custom.trim());
  return path.join(os.homedir(), '.sayhi-agent-cli');
}

export function ensureDir(dir: string): void {
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  try {
    fs.chmodSync(dir, 0o700);
  } catch {
    // 某些文件系统不支持改权限，忽略
  }
}

// 临时文件 + fsync + 原子重命名，保证写入原子性。
export function writeFileAtomic(file: string, text: string): void {
  ensureDir(path.dirname(file));
  const tmp = `${file}.tmp-${crypto.randomUUID()}`;
  const fd = fs.openSync(tmp, 'wx', 0o600);
  try {
    fs.writeSync(fd, text);
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  try {
    fs.chmodSync(tmp, 0o600);
  } catch {
    // 忽略
  }
  fs.renameSync(tmp, file);
}

// 写入已有项目/父目录内的文件：目录不存在才创建，绝不 chmod 已存在目录、不改其它配置。
export function writeFileAtomicKeepDir(file: string, text: string): void {
  const dir = path.dirname(file);
  try {
    if (!fs.existsSync(dir)) fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  } catch {
    // 忽略：交由后续写入报错
  }
  const tmp = `${file}.tmp-${crypto.randomUUID()}`;
  const fd = fs.openSync(tmp, 'wx', 0o600);
  try {
    fs.writeSync(fd, text);
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  fs.renameSync(tmp, file);
}

// 读文件：不跟随软链接，指向外部的链接一律拒绝。
export function readText(file: string, maxBytes = MAX_ARTIFACT_BYTES): string | undefined {
  try {
    const st = fs.lstatSync(file);
    if (st.isSymbolicLink() || !st.isFile() || st.size > maxBytes) return undefined;
    return fs.readFileSync(file, 'utf8');
  } catch {
    return undefined;
  }
}

// 读目录名：目录本身是软链接时返回空，不跟随到外部。
export function listDirNames(dir: string): string[] {
  try {
    const st = fs.lstatSync(dir);
    if (st.isSymbolicLink() || !st.isDirectory()) return [];
    return fs.readdirSync(dir);
  } catch {
    return [];
  }
}

export function readJson<T>(file: string): T | undefined {
  const text = readText(file);
  if (text === undefined) return undefined;
  try {
    return JSON.parse(text) as T;
  } catch {
    return undefined;
  }
}

export function writeJson(file: string, value: unknown): void {
  writeFileAtomic(file, JSON.stringify(value, null, 2) + '\n');
}

export function writeJsonKeepDir(file: string, value: unknown): void {
  writeFileAtomicKeepDir(file, JSON.stringify(value, null, 2) + '\n');
}

export function digest(text: string): string {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

export function canonical(p: string): string | undefined {
  try {
    return fs.realpathSync(p);
  } catch {
    return undefined;
  }
}

export function inside(root: string, child: string): boolean {
  const rel = path.relative(root, child);
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
}

export type HookCwdRelation = 'same' | 'ancestor' | 'descendant' | 'outside';

// 统一 Hook 目录关系：迁移入口必须显式登记，并在每次判定时重验真实根。
export function hookCwdRelation(project: ProjectRecord, cwd: string, root: string): HookCwdRelation {
  if (cwd === root) return 'same';
  if (inside(root, cwd)) return 'descendant';
  const blockedAncestor = cwd === path.dirname(cwd) || cwd === canonical(os.homedir());
  if (blockedAncestor) return 'outside';
  if (inside(cwd, root)) return 'ancestor';
  const alias =
    typeof project.rootAlias === 'string' && path.isAbsolute(project.rootAlias) ? path.resolve(project.rootAlias) : '';
  // alias 一旦失效或改指其他真实根，迁移入口授权立即失效。
  if (!alias || alias === root || root !== project.root || canonical(alias) !== root) return 'outside';
  // cwd 已是 canonical，而 alias 保留登记时的词法路径；逐级规范化 alias 的祖先后精确比较。
  // 只接受 alias 的祖先，不扩大为当前 cwd 的所有祖先或无关会话授权。
  let ancestor = path.dirname(alias);
  while (true) {
    if (canonical(ancestor) === cwd) return 'ancestor';
    const parent = path.dirname(ancestor);
    if (parent === ancestor) break;
    ancestor = parent;
  }
  return 'outside';
}

export function clip(text: string, max = MAX_TEXT): string {
  return text.length <= max ? text : text.slice(0, max) + '…（已截断）';
}

// 记录前脱敏：不落盘密钥样式内容。
export function scrub(text: string): string {
  return text
    .replace(/sk-[A-Za-z0-9_-]{16,}/g, '[已脱敏]')
    .replace(/AKIA[0-9A-Z]{12,}/g, '[已脱敏]')
    .replace(/\b(?:gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{16,})/g, '[已脱敏]')
    .replace(/\bxox[baprs]-[A-Za-z0-9-]{16,}/g, '[已脱敏]')
    .replace(/\bBearer\s+[A-Za-z0-9._~+/=-]{12,}/gi, 'Bearer [已脱敏]')
    .replace(/-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----/g, '[已脱敏]')
    .replace(/-----BEGIN [A-Z ]*PRIVATE KEY-----/g, '[已脱敏]')
    // 只针对 JSON 凭据字面量：key 与 value 均为双引号字符串，不匹配赋值、比较等代码表达式。
    .replace(/("(?:api[_-]?key|bearer|(?:access[_-]?|refresh[_-]?|id[_-]?)?token|secret|password)"\s*:\s*")((?:\\.|[^"\\\r\n]){8,})(")/gi, '$1[已脱敏]$3');
}

// 入库前判定：审查材料必须 UTF8 原样保留，疑似凭据直接拒绝。
export function hasSecret(text: string): boolean {
  return scrub(text) !== text;
}

export function hubBase(): string {
  const base = proc.env.SAYHI_HUB_BASE;
  if (base && base.trim()) return base.trim().replace(/\/+$/, '');
  const port = proc.env.SAYHI_HUB_PORT ?? '8098';
  return `http://127.0.0.1:${port}`;
}

export function runUrl(projectId: string, runId: string): string {
  return `${hubBase()}/external.html?project=${encodeURIComponent(projectId)}&run=${encodeURIComponent(runId)}`;
}

// ---------- 项目 ----------

export function projectFile(id: string): string {
  return path.join(homeRoot(), 'projects', `${id}.json`);
}

export function loadProject(id: string): ProjectRecord | undefined {
  if (!ID_RE.test(id)) return undefined;
  const p = readJson<ProjectRecord>(projectFile(id));
  if (!p || typeof p.root !== 'string' || !p.root) return undefined;
  return p;
}

export function saveProject(p: ProjectRecord): void {
  writeJson(projectFile(p.projectId), p);
}

export function listProjects(): ProjectRecord[] {
  const dir = path.join(homeRoot(), 'projects');
  const result: ProjectRecord[] = [];
  const names = listDirNames(dir);
  for (const n of names) {
    if (!n.endsWith('.json')) continue;
    const p = loadProject(n.slice(0, -5));
    if (p) result.push(p);
  }
  result.sort((a, b) => (a.projectId < b.projectId ? -1 : 1));
  return result;
}

// ---------- run ----------

export function runDir(projectId: string, runId: string): string {
  return path.join(homeRoot(), 'projects', projectId, 'runs', runId);
}

export function manifestFile(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'manifest.json');
}

export function eventsDir(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'events');
}

export function artifactsDir(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'artifacts');
}

export function loadManifest(projectId: string, runId: string): Manifest | undefined {
  if (!ID_RE.test(projectId) || !ID_RE.test(runId)) return undefined;
  const m = readJson<Manifest>(manifestFile(projectId, runId));
  if (!m || m.projectId !== projectId || m.runId !== runId || typeof m.stages !== 'object') return undefined;
  return m;
}

// 只采集客户端实际输出的模型名。按尝试号关联，晚到的原会话收口不依赖阶段当前指针。
export function recordReportedModel(m: Manifest, attemptId: string, value: string): void {
  if (!m.attemptConfigs?.some(item => item.attemptId === attemptId)) return;
  const observed = snapshotModel(value);
  if (observed && !m.reportedModels?.[attemptId]) (m.reportedModels ??= {})[attemptId] = observed;
}

export function saveManifest(m: Manifest): void {
  m.updatedAt = new Date().toISOString();
  writeJson(manifestFile(m.projectId, m.runId), m);
}

export function listRuns(projectId: string): Manifest[] {
  const dir = path.join(homeRoot(), 'projects', projectId, 'runs');
  const result: Manifest[] = [];
  const names = listDirNames(dir);
  for (const n of names) {
    const m = loadManifest(projectId, n);
    if (m) result.push(m);
  }
  result.sort((a, b) => (a.createdAt < b.createdAt ? 1 : -1));
  return result;
}

export function newStage(): StageState {
  return {
    status: 'pending',
    attemptId: '',
    client: '',
    model: '',
    sessionId: '',
    startedAt: '',
    endedAt: '',
    exitCode: null,
    terminal: '',
    reason: '',
    tokens: unknownTokens(),
  };
}

export function newManifest(projectId: string, runId: string, title: string, brief: string): Manifest {
  const now = new Date().toISOString();
  const stages: Record<string, StageState> = {};
  for (const s of STAGE_NAMES) stages[s] = newStage();
  return {
    version: VERSION,
    namespace: NAMESPACE,
    projectId,
    runId,
    title,
    brief,
    state: 'created',
    currentStage: 'design',
    createdAt: now,
    updatedAt: now,
    activeAttemptId: '',
    attemptSeq: 0,
    pid: 0,
    stages,
    artifacts: [],
  };
}

// ---------- 事件 ----------

// eventId 由 dedupKey 派生：重复投递落到同一文件名，天然幂等，不重复累计用量。
export function eventIdOf(dedupKey: string): string {
  return digest(dedupKey).slice(0, 32);
}

export function newEvent(p: {
  projectId: string;
  runId: string;
  attemptId: string;
  agent: string;
  stage: string;
  type: string;
  title: string;
  body: string;
  model: string;
  sessionId: string;
  tokens: Tokens;
  provenance: Provenance;
  source: string;
  nativeId?: string;
  reasonCode?: string;
  evidence?: DenialEvidence;
  dedupKey: string;
}): EventRecord {
  const now = new Date().toISOString();
  return {
    version: VERSION,
    namespace: NAMESPACE,
    eventId: eventIdOf(p.dedupKey),
    time: now,
    receivedAt: now,
    projectId: p.projectId,
    runId: p.runId,
    attemptId: p.attemptId,
    agent: p.agent,
    stage: p.stage,
    type: p.type,
    title: p.title,
    body: clip(scrub(p.body)),
    model: p.model,
    tokens: p.tokens,
    sessionId: p.sessionId,
    nativeSession: p.sessionId !== '',
    provenance: p.provenance,
    source: p.source,
    nativeId: p.nativeId ?? '',
    ...(p.reasonCode ? { reasonCode: p.reasonCode } : {}),
    ...(p.evidence ? { evidence: p.evidence } : {}),
    dedupKey: p.dedupKey,
  };
}

export function eventFile(projectId: string, runId: string, eventId: string): string {
  return path.join(eventsDir(projectId, runId), `${eventId}.json`);
}

// 事件不可覆盖：独占创建（wx），已存在即视为重复投递。
export function appendEvent(ev: EventRecord): boolean {
  const file = eventFile(ev.projectId, ev.runId, ev.eventId);
  let fd = -1;
  try {
    ensureDir(path.dirname(file));
    fd = fs.openSync(file, 'wx', 0o600);
  } catch {
    return false;
  }
  try {
    fs.writeSync(fd, JSON.stringify(ev) + '\n');
    fs.fsyncSync(fd);
  } finally {
    fs.closeSync(fd);
  }
  return true;
}

export function listEvents(projectId: string, runId: string): EventRecord[] {
  const dir = eventsDir(projectId, runId);
  const result: EventRecord[] = [];
  const names = listDirNames(dir);
  for (const n of names) {
    if (!/^[a-f0-9]{32}\.json$/.test(n)) continue;
    const ev = readJson<EventRecord>(path.join(dir, n));
    if (ev && typeof ev.eventId === 'string') result.push(ev);
  }
  result.sort((a, b) => (a.time === b.time ? (a.eventId < b.eventId ? -1 : 1) : a.time < b.time ? -1 : 1));
  return result;
}

// ---------- 产物 ----------

export function putArtifact(
  projectId: string,
  runId: string,
  kind: ArtifactKind,
  stage: string,
  label: string,
  text: string,
): Artifact {
  const sha = digest(text);
  const ext = kind === 'patch' ? 'diff' : kind === 'receipt' ? 'json' : 'md';
  const file = `${sha}.${ext}`;
  const full = path.join(artifactsDir(projectId, runId), file);
  if (!fs.existsSync(full)) writeFileAtomic(full, text);
  return { kind, sha256: sha, file, stage, label, bytes: utf8Bytes(text), createdAt: new Date().toISOString() };
}

export function artifactPath(projectId: string, runId: string, file: string): string | undefined {
  if (!ARTIFACT_FILE_RE.test(file)) return undefined;
  return path.join(artifactsDir(projectId, runId), file);
}

export function latestArtifact(m: Manifest, kind: ArtifactKind): Artifact | undefined {
  let best: Artifact | undefined;
  for (const a of m.artifacts) {
    if (a.kind !== kind) continue;
    if (!best || a.createdAt >= best.createdAt) best = a;
  }
  return best;
}

export function registerArtifact(m: Manifest, a: Artifact): void {
  // 同一内容重复登记：移到末尾并刷新时间，A→B→A 必须反映真正最新的补丁。
  const idx = m.artifacts.findIndex((x) => x.kind === a.kind && x.sha256 === a.sha256);
  if (idx >= 0) m.artifacts.splice(idx, 1);
  m.artifacts.push(a);
}

// ---------- 绑定 ----------

export function sessionBindingFile(sessionId: string): string {
  return path.join(homeRoot(), 'bindings', `session-${digest(sessionId).slice(0, 32)}.json`);
}

export function projectBindingFile(projectId: string): string {
  return path.join(homeRoot(), 'bindings', `project-${projectId}.json`);
}

export function loadSessionBinding(sessionId: string): SessionBinding | undefined {
  const b = readJson<SessionBinding>(sessionBindingFile(sessionId));
  if (!b || typeof b.sessionId !== 'string' || typeof b.projectId !== 'string') return undefined;
  return b;
}

export function loadProjectBinding(projectId: string): ProjectBinding | undefined {
  const b = readJson<ProjectBinding>(projectBindingFile(projectId));
  if (!b || typeof b.projectId !== 'string' || typeof b.runId !== 'string') return undefined;
  return b;
}

export function saveSessionBinding(b: SessionBinding): void {
  writeJson(sessionBindingFile(b.sessionId), b);
}

export function saveProjectBinding(b: ProjectBinding): void {
  writeJson(projectBindingFile(b.projectId), b);
}

export function removeFile(file: string): boolean {
  try {
    if (!fs.existsSync(file)) return false;
    fs.unlinkSync(file);
    return true;
  } catch {
    return false;
  }
}

export function listBindings(): { sessions: SessionBinding[]; projects: ProjectBinding[] } {
  const dir = path.join(homeRoot(), 'bindings');
  const sessions: SessionBinding[] = [];
  const projects: ProjectBinding[] = [];
  const names = listDirNames(dir);
  for (const n of names) {
    if (!n.endsWith('.json')) continue;
    const full = path.join(dir, n);
    if (n.startsWith('session-')) {
      const b = readJson<SessionBinding>(full);
      if (b && typeof b.sessionId === 'string') sessions.push(b);
    } else if (n.startsWith('project-')) {
      const b = readJson<ProjectBinding>(full);
      if (b && typeof b.projectId === 'string') projects.push(b);
    }
  }
  return { sessions, projects };
}

// Hook 目标解析：只认显式绑定；祖先项目层必须「会话绑定 + canonical cwd 逐字相等」。
export type HookTarget = { project: ProjectRecord; runId: string; cwd: string } | { ignore: string };

// scopeProjectId 非空 = 祖先项目层命令：只认该项目的显式会话绑定；没有匹配会话绑定时完全忽略。
export function resolveHookTarget(input: HookInput, scopeProjectId = ''): HookTarget {
  const raw = typeof input.cwd === 'string' ? input.cwd : '';
  if (!raw || !path.isAbsolute(raw)) return { ignore: 'cwd_invalid' };
  const cwd = canonical(raw);
  if (!cwd) return { ignore: 'cwd_unresolved' };

  const sessionId = typeof input.session_id === 'string' ? input.session_id : '';
  const sb = sessionId ? loadSessionBinding(sessionId) : undefined;
  if (sb) {
    const proj = loadProject(sb.projectId);
    if (!proj) return { ignore: 'binding_project_missing' };
    if (scopeProjectId && proj.projectId !== scopeProjectId) return { ignore: 'scope_project_mismatch' };
    const root = canonical(proj.root);
    if (!root) return { ignore: 'binding_root_unresolved' };
    const relation = hookCwdRelation(proj, cwd, root);
    if (relation === 'outside') return { ignore: 'binding_cwd_outside' };
    if (relation === 'ancestor' && scopeProjectId !== proj.projectId) return { ignore: 'scope_project_required' };
    // 必须与绑定记录的实际规范 cwd 逐字相等。
    const bound = sb.cwd ? canonical(sb.cwd) : undefined;
    if (!bound || bound !== cwd) return { ignore: 'binding_cwd_mismatch' };
    // 不得匹配兄弟项目：cwd 落在别的已登记项目根之内（或等于它）一律忽略。
    for (const p of listProjects()) {
      if (p.projectId === proj.projectId) continue;
      const other = canonical(p.root);
      if (other && other !== root && inside(other, cwd)) {
        const registeredParent = inside(other, root) && inside(root, cwd);
        if (!registeredParent) return { ignore: 'sibling_project' };
      }
    }
    return { project: proj, runId: sb.runId, cwd };
  }

  // 祖先模式：没有匹配的会话绑定时完全忽略，绝不凭祖先项目级绑定兜底。
  if (scopeProjectId) return { ignore: 'scope_no_session_binding' };

  // 未绑定会话：只接受 cwd 与已登记项目根完全相等，且存在项目级绑定。
  const exact = listProjects().filter((p) => canonical(p.root) === cwd);
  if (exact.length !== 1) return { ignore: 'no_binding' };
  const proj = exact[0];
  const pb = loadProjectBinding(proj.projectId);
  if (!pb) return { ignore: 'no_binding' };
  return { project: proj, runId: pb.runId, cwd };
}

// ---------- 决定（Hub 写，本模块只读） ----------

export function listDecisions(projectId: string, runId: string): Decision[] {
  if (!ID_RE.test(projectId) || !ID_RE.test(runId)) return [];
  const dir = path.join(homeRoot(), 'decisions', projectId, runId);
  const result: Decision[] = [];
  const names = listDirNames(dir);
  for (const n of names) {
    if (!/^[a-f0-9]{64}\.json$/.test(n)) continue;
    const d = readJson<Decision>(path.join(dir, n));
    if (!d || typeof d.decisionId !== 'string') continue;
    // 目录与内容必须一致：projectId/runId 与入参相同，decisionId 与文件名相同。
    if (d.projectId !== projectId || d.runId !== runId) continue;
    if (d.decisionId !== n.slice(0, -5)) continue;
    result.push(d);
  }
  result.sort((a, b) => (a.createdAt < b.createdAt ? -1 : 1));
  return result;
}

// ---------- 诊断：只保留脱敏错误码计数 ----------

export function bumpDiagnostic(code: string): void {
  const safe = code.replace(/[^a-z0-9_.]/gi, '_').slice(0, 64);
  const file = path.join(homeRoot(), 'diagnostics', `${safe}.count`);
  const current = readText(file, 64);
  const n = current ? Number.parseInt(current.trim(), 10) : 0;
  writeFileAtomic(file, String((Number.isFinite(n) ? n : 0) + 1) + '\n');
}

// ---------- 独占锁与存活判定：拒绝并发发起/恢复/导入/补丁登记 ----------

export function tryLock(key: string, reclaimStale = false): (() => void) | undefined {
  const dir = path.join(homeRoot(), 'locks');
  ensureDir(dir);
  const file = path.join(dir, `${digest(key).slice(0, 32)}.lock`);
  const token = String(proc.pid);
  const create = (): number => {
    const fd = fs.openSync(file, 'wx', 0o600);
    try {
      fs.writeSync(fd, token);
      fs.fsyncSync(fd);
    } catch (e) {
      try {
        fs.closeSync(fd);
      } catch {
        // 忽略
      }
      removeFile(file);
      throw e;
    }
    return fd;
  };
  let fd = -1;
  try {
    fd = create();
  } catch {
    if (!reclaimStale) return undefined;
    // 显式恢复：先独占 recovery guard；guard 内复读原锁、确认确凿死 PID 后才删旧锁并 wx 创建。
    // 不用无保护的改名回收：并发 resume 只有一个能拿到 guard，另一个直接拒绝，绝不抢走别人的新活锁。
    // guard 不做自动重试；残留 guard 需人工删除后重试。
    const guardFile = `${file}.recover`;
    const guardToken = `${proc.pid}:${crypto.randomUUID()}`;
    let guardFd = -1;
    try {
      guardFd = fs.openSync(guardFile, 'wx', 0o600);
      fs.writeSync(guardFd, guardToken);
      fs.fsyncSync(guardFd);
    } catch {
      if (guardFd >= 0) {
        try {
          fs.closeSync(guardFd);
        } catch {
          // 忽略
        }
        removeFile(guardFile);
      }
      return undefined;
    }
    try {
      const existing = readText(file, 64);
      if (existing === undefined) return undefined;
      const pid = Number.parseInt(existing.trim(), 10);
      if (!Number.isInteger(pid) || pid <= 0 || pid === proc.pid) return undefined;
      // 只有确凿 ESRCH 才视为死亡；权限不足或无法确认一律拒绝回收。
      if (pidState(pid) !== 'dead') return undefined;
      const again = readText(file, 64);
      if (again === undefined || again !== existing) return undefined;
      if (!removeFile(file)) return undefined;
      try {
        fd = create();
      } catch {
        return undefined;
      }
    } finally {
      // guard 无条件释放：任何路径都不能留下孤儿 guard 挡住后续恢复。
      try {
        fs.closeSync(guardFd);
      } catch {
        // 忽略
      }
      const current = readText(guardFile, 128);
      if (current !== undefined && current.trim() === guardToken) removeFile(guardFile);
    }
  }
  let released = false;
  return () => {
    if (released) return;
    released = true;
    try {
      fs.closeSync(fd);
    } catch {
      // 忽略
    }
    // 只删除仍属于自己的锁，绝不误删他人新建的活锁。
    const current = readText(file, 64);
    if (current !== undefined && current.trim() === token) removeFile(file);
  };
}

export type PidState = 'alive' | 'dead' | 'unknown';

// 只有确定 ESRCH 才算死亡；EPERM 视为仍在，其余按“无法确认”处理，绝不回收。
export function pidState(pid: number): PidState {
  if (!Number.isInteger(pid) || pid <= 0) return 'unknown';
  try {
    proc.kill(pid, 0);
    return 'alive';
  } catch (e) {
    const code = (e as { code?: string }).code;
    if (code === 'ESRCH') return 'dead';
    if (code === 'EPERM') return 'alive';
    return 'unknown';
  }
}

export function pidAlive(pid: number): boolean {
  return pidState(pid) !== 'dead';
}
