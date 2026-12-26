// Hub 自主调度的本机小工具：可信提交、隔离 worktree、完整补丁与固定阶段提示。
// 不读取环境凭据，不接受 shell 命令；可执行文件只来自调用方显式传入的本机配置。
import { crypto, fs, path, proc, spawn, utf8Bytes, type Child } from './node.mts';
import {
  MAX_ARTIFACT_BYTES,
  VERSION,
  artifactPath,
  canonical,
  hasSecret,
  homeRoot,
  inside,
  latestArtifact,
  readText,
  runDir,
  writeJson,
  type Manifest,
  type ProjectRecord,
} from './store.mts';

export type AutonomyRequest = {
  version: number;
  projectId: string;
  runId: string;
  confirmRetry: boolean;
  pauseId?: string;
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
  lastRequestCreatedAt: string;
  designReadDeniedRetries: number;
  designReadDeniedAttemptId: string;
  designReadDeniedTools: string;
  designReadDeniedRecheckStatus: string;
  designReadDeniedRecheckAttemptId: string;
  designReadDeniedRecheckTargetAttemptId: string;
  designReadDeniedSessionId: string;
};

export type WorktreeRecord = {
  version: number;
  projectId: string;
  runId: string;
  baseRevision: string;
  cwd: string;
  gitDir: string;
  commonDir: string;
  projectRoot: string;
  baselineSensitive: Record<string, string>;
  baselineSensitiveDirs: string[];
  baselineSymlinks: Record<string, string>;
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
      currentStage: typeof v.currentStage === 'string' ? v.currentStage : '',
      route: typeof v.route === 'string' ? v.route : '',
      waitingOn: typeof v.waitingOn === 'string' ? v.waitingOn : '',
      confirmRetry: v.confirmRetry === true,
      retryStage: typeof v.retryStage === 'string' ? v.retryStage : '',
      lastConsumedPauseId: typeof v.lastConsumedPauseId === 'string' ? v.lastConsumedPauseId : '',
      launchInFlight,
      lastRequestCreatedAt: typeof v.lastRequestCreatedAt === 'string' ? v.lastRequestCreatedAt : '',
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
    createdAt: new Date(nowMs).toISOString(),
  };
  writeJson(autonomyRequestFile(projectId, runId), request);
}

function worktreeFile(projectId: string, runId: string): string {
  return path.join(runDir(projectId, runId), 'autonomy-worktree.json');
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

export async function prepareWorktree(
  project: ProjectRecord,
  manifest: Manifest,
  gitBin: string,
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
  const existing = loadWorktree(project.projectId, manifest.runId);
  if (existing) {
    if (existing.baseRevision !== baseRevision && manifest.stages.develop?.status !== 'done') {
      throw new Error('原仓库基线已变化且开发尚未完成，保留现场并暂停');
    }
    await verifyWorktree(existing, project, gitBin);
    return existing;
  }
  const parent = path.join(homeRoot(), 'worktrees', project.projectId);
  const cwd = path.join(parent, manifest.runId);
  if (lstatOrNull(cwd)) throw new Error('隔离目录已存在但没有可信登记，拒绝复用');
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
  options?: { designPlainRetry?: boolean },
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
