// 三类客户端协议适配：只抽取公开文本、工具名、终态与用量。
// 固定 argv、禁止 shell、任务简报经 stdin 传入；不落盘原始参数、环境与模型原始流。
import { clearTimer, path, proc, setTimer, spawn, spawnSync, type Child } from './node.mts';
import {
  digest,
  knownTokens,
  scrub,
  unknownTokens,
  UUID_RE,
  type DenialEvidence,
  type RecoveryCategory,
  type Tokens,
} from './store.mts';
import {
  isStrictLowerUuid,
  matchAgyReadFilePreExecDeny,
  verifyAgyNativeDesignReadDenial,
  verifyAgyReadFileDeniedPath,
} from './agy-design-denial-evidence.mts';

export type ClientName = 'claude' | 'mcode' | 'agy';
export const CLIENT_NAMES: readonly string[] = ['claude', 'mcode', 'agy'];

export type Emit = (e: { type: string; title: string; body: string }) => void;

export type Outcome = {
  status: 'succeeded' | 'failed' | 'unknown';
  /** 仅记录实际原生流里可信的模型字段，失败终态同样可用。 */
  observedModel?: string;
  exitCode: number | null;
  sessionId: string;
  model: string;
  tokens: Tokens;
  usage: Json;
  terminal: string;
  reason: string;
  finalText: string;
  tools: number;
  executedTools: number;
  hasSideEffects: boolean;
  denied: number;
  deniedTools: string[];
  turns: number;
  strict: boolean;
  /** 仅从 Claude 唯一可信失败终态或 Antigravity Opus 独立复核可信供应商 5h 限额失败终态识别；普通正文、工具与模糊 429 永远为 false。 */
  quota5h: boolean;
  /** 明确额度耗尽回执（含 quota5h 以及全 Neon 等路线的明确供应商额度错误元数据；绝不从普通正文、工具或裸 429 推断）。 */
  quotaExhausted: boolean;
  /** 从受信任限额错误元数据中提取的脱敏恢复时间提示（无则空串）。 */
  quotaResetAt: string;
  /** 仅从受信任错误元数据识别的登录/鉴权失效。 */
  authError: boolean;
  /** 仅从受信任错误元数据或结构化拒权证据识别的明确拒绝。 */
  rejected: boolean;
  /** 仅在本地创建子进程前同步失败（spawn 未创建进程）时为 true；断线与进程退出永不为 true。 */
  notSentConfirmed: boolean;
  /** 统一恢复分类（只基于受信任终态或发包前阻断证据，缺证据保守归入 DISPATCHED_NO_TERMINAL）。 */
  failureCategory: RecoveryCategory;
  /** 仅从自主设计阶段 agy 唯一可信终态与结构化只读工具权限拒绝证据识别；零已执行工具、零副作用、已确认真实模型身份。 */
  readOnlyToolDenied: boolean;
  permissionDenial?: DenialEvidence;
  /** 协议/模型/会话绑定错配分类（用于上层识别 HANDOFF_MISMATCH 并停下请用户核对）。 */
  mismatchCode?: 'HANDOFF_MISMATCH' | 'PROTOCOL_MISMATCH';
};

export type Launch = {
  client: ClientName;
  bin: string;
  prompt: string;
  stage: string;
  settings: string;
  model: string;
  /** 仅 CLI 核实“当前补丁 + 显式模型”后才启用 Claude 原生严格复核。 */
  strictReview?: boolean;
  /** Hub 固定状态机使用：设计只读，开发允许在隔离 cwd 内编辑。 */
  autonomous?: boolean;
  /** 仅自主设计二次纯文本续跑传入：二次尝试绝不再触发 DESIGN_READ_DENIED。 */
  designPlainRetry?: boolean;
  timeoutMs: number;
  cwd: string;
  /** 可选：登记的项目根及其迁移入口，用于校验只读拒权目标是否属于当前项目公开文件。 */
  projectRoot?: string;
  projectRootAlias?: string;
};

type Json = Record<string, unknown>;

function obj(v: unknown): Json {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Json) : {};
}

function arr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : '';
}

function num(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined;
}

function nonNegInt(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isInteger(v) && v >= 0 ? v : undefined;
}

function countServerTools(raw: unknown): number {
  if (raw === undefined || raw === null) return 0;
  if (typeof raw !== 'object' || Array.isArray(raw)) return -1;
  let total = 0;
  for (const v of Object.values(raw as Json)) {
    const n = nonNegInt(v);
    if (n === undefined) return -1;
    total += n;
  }
  return total;
}

// Antigravity 复核严格配置：toolPermission=strict，禁 shell/网络/读写/mcp；不可被任意 settings 替换。
export const REVIEW_SETTINGS =
  '{"permissions":{"toolPermission":"strict","deny":["command(*)","read_url(*)","execute_url(*)","read_file(*)","write_file(*)","mcp(*)"]},"agentMode":"accept-edits"}';
// Antigravity 自主开发严格配置：配合 --sandbox 与 --mode accept-edits，禁 shell/网络/mcp，仅保留工作区只读与源码编辑。
export const AUTONOMOUS_DEVELOP_SETTINGS =
  '{"permissions":{"toolPermission":"strict","deny":["command(*)","read_url(*)","execute_url(*)","mcp(*)"]},"agentMode":"accept-edits"}';

const KIMI_DEVELOP_MODEL = 'kimi-k3-1-pro-261024';
const KIMI_DEVELOP_ASSISTANT_ALIAS = 'kimi-k3.1-pro';
const GLM_REVIEW_MODEL = 'glm-5-4-261123';
const OPUS_REVIEW_MODEL = 'claude-opus-5-5-high';
export const MCODE_M4_CLI_MODEL = 'minimax/MiniMax-M4';
const MCODE_M4_RECEIPT_MODEL = 'MiniMax-M4';
const CLAUDE_QUOTA_5H_RESULT_RE =
  /^API Error: Request rejected \(429\) \u00b7 You have exceeded the 5-hour usage quota\. It will reset at (\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?)(?: ?(Z|[+-]\d{2}:?\d{2}))(?: [A-Za-z0-9_+.-]{1,16})?\.(?: [^\r\n]*)?$/;
const AGY_QUOTA_5H_TEXT_RE =
  /\b5[- ]hour\s+third[- ]party\s+usage\s+limit\s+(?:reached|exceeded)\b|\b(?:reached|exceeded)\s+(?:your\s+|the\s+)?5[- ]hour\s+third[- ]party\s+usage\s+limit\b/i;
const QUOTA_EXHAUSTED_TEXT_RE =
  /\b(?:quota[_\s-]?exceeded|insufficient[_\s-]?quota|usage[_\s-]?limit[_\s-]?(?:reached|exceeded)|rate[_\s-]?limit[_\s-]?exceeded|exceeded\s+(?:your\s+|the\s+)?(?:\d+[- ]?hour\s+)?(?:usage\s+)?(?:quota|limit)|(?:5[- ]?hour|daily|monthly|weekly|individual)\s+(?:third[- ]?party\s+)?(?:usage\s+)?(?:quota|limit)\s+(?:reached|exceeded))\b/i;
const AUTH_ERROR_TEXT_RE =
  /\b(?:authentication[_\s-]?error|unauthenticated|unauthorized|invalid[_\s-]?api[_\s-]?key|not\s+logged\s+in|login\s+required|please\s+log\s*in|session\s+expired|token\s+expired|oauth\s+token\s+(?:expired|invalid)|credentials?\s+(?:expired|invalid|missing)|auth\s+failed)\b/i;
const REJECTED_ERROR_TEXT_RE =
  /\b(?:permission[_\s-]?denied|policy[_\s-]?violation|content[_\s-]?policy|safety[_\s-]?block|access[_\s-]?denied|request[_\s-]?blocked)\b/i;
const RESET_TIME_TEXT_RE =
  /(?:will\s+reset\s+at|reset(?:s)?\s+at|available\s+again\s+at)\s+(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?: ?(?:Z|[+-]\d{2}:?\d{2}))?(?: [A-Za-z0-9_+.-]{1,16})?)/i;
const AGY_ERROR_TEXT_KEYS: readonly string[] = [
  'error_message',
  'errorMessage',
  'user_error_message',
  'userErrorMessage',
  'model_error_message',
  'modelErrorMessage',
  'short_error',
  'shortError',
  'full_error',
  'fullError',
  'error',
  'message',
  'reason',
  'detail',
  'error_reason',
  'errorReason',
  'error_detail',
  'errorDetail',
];
const AGY_ERROR_OBJECT_KEYS: readonly string[] = [
  'error',
  'error_message',
  'errorMessage',
  'details',
  'error_details',
  'errorDetails',
  'cause',
  'quota',
  'rate_limit',
  'rateLimit',
];
const READ_ONLY_TOOL_NAMES = new Set([
  'read_file',
  'view_file',
  'view_file_outline',
  'view_code_item',
  'list_dir',
  'list_directory',
  'find_by_name',
  'glob',
  'grep',
  'grep_search',
  'search_files',
  'read_directory',
]);
const TOOL_ID_RE = /^([A-Za-z][A-Za-z0-9_-]*)(?:\([\s\S]*\))?$/;
const AGY_DESIGN_DENY_READ_FILE_ACTIVE = (() => {
  try {
    const parsed: unknown = JSON.parse(REVIEW_SETTINGS);
    const perms = obj(obj(parsed).permissions);
    return perms.toolPermission === 'strict' && arr(perms.deny).includes('read_file(*)');
  } catch {
    return false;
  }
})();
const AGY_STEP_ERROR_DIRECT_KEYS: readonly string[] = [
  'error_details',
  'errorDetails',
  'error_message',
  'errorMessage',
  'error',
];
const AGY_STEP_ERROR_NESTED_TEXT_KEYS: readonly string[] = [
  'error_details',
  'errorDetails',
  'error_message',
  'errorMessage',
  'details',
  'detail',
  'message',
  'error',
];
const AGY_STEP_ERROR_NESTED_OBJ_KEYS: readonly string[] = [
  'error_details',
  'errorDetails',
  'error_message',
  'errorMessage',
  'details',
  'error',
];
const AGY_TARGET_PATH_KEYS: readonly string[] = [
  'file_path',
  'filePath',
  'path',
  'Path',
  'target_file',
  'targetFile',
  'notebook_path',
  'absolute_path',
  'AbsolutePath',
];
const AGY_DENIED_STATUSES = new Set(['denied', 'permission_denied', 'cortex_step_status_denied']);
const AGY_PRE_EXEC_STATUSES = new Set([
  '',
  'pending',
  'waiting',
  'waiting_for_permission',
  'queued',
  'created',
  'cortex_step_status_pending',
  'cortex_step_status_waiting',
]);
const AGY_ACTIVE_STATUSES = new Set(['active', 'cortex_step_status_active']);
const AGY_ERROR_STATUSES = new Set(['error', 'cortex_step_status_error']);
const AGY_SUCCESS_STATUSES = new Set([
  'done',
  'completed',
  'success',
  'succeeded',
  'ok',
  'executed',
  'cortex_step_status_done',
  'cortex_step_status_completed',
]);
const AGY_EXECUTED_STATUSES = new Set([
  ...AGY_SUCCESS_STATUSES,
  'failed',
  ...AGY_ERROR_STATUSES,
]);
const AGY_PASSIVE_NON_TOOL_STEP_TYPES = new Set([
  'user',
  'user_input',
  'planner_response',
  'thought',
  'thinking',
  'reasoning',
  'assistant',
  'assistant_message',
  'message',
  'response',
  'text',
  'output',
  'checkpoint',
  'ephemeral_message',
  'conversation_history',
  'knowledge_artifacts',
]);

type AgyStepPhase = 'empty' | 'pre_exec' | 'active' | 'error' | 'denied' | 'success' | 'other';

function isAgyAutonomousFirstDesignWithDenyReadFile(l: Launch): boolean {
  return (
    l.client === 'agy' &&
    l.autonomous === true &&
    l.stage === 'design' &&
    l.designPlainRetry !== true &&
    AGY_DESIGN_DENY_READ_FILE_ACTIVE
  );
}

function isAgyDeniedStatus(status: string): boolean {
  return AGY_DENIED_STATUSES.has(status.trim().toLowerCase());
}

function classifyAgyStepPhase(lowState: string): AgyStepPhase {
  if (!lowState) return 'empty';
  if (isAgyDeniedStatus(lowState)) return 'denied';
  if (AGY_PRE_EXEC_STATUSES.has(lowState)) return 'pre_exec';
  if (AGY_ACTIVE_STATUSES.has(lowState)) return 'active';
  if (AGY_ERROR_STATUSES.has(lowState)) return 'error';
  if (AGY_SUCCESS_STATUSES.has(lowState)) return 'success';
  return 'other';
}

function canonicalAgyStateToken(lowState: string): string {
  return lowState.replace(/^cortex_step_status_/, '');
}

function extractAgyStepState(sources: Json[]): { lowState: string; phase: AgyStepPhase; conflict: boolean } {
  let chosen = '';
  let chosenCanon = '';
  let conflict = false;
  for (const src of sources) {
    for (const key of ['status', 'state']) {
      const val = src[key];
      if (val === undefined || val === null) continue;
      if (typeof val !== 'string') {
        conflict = true;
        continue;
      }
      const low = val.trim().toLowerCase();
      if (!low) continue;
      const canon = canonicalAgyStateToken(low);
      if (!chosen) {
        chosen = low;
        chosenCanon = canon;
      } else if (chosenCanon !== canon) {
        conflict = true;
      }
    }
  }
  return { lowState: chosen, phase: classifyAgyStepPhase(chosen), conflict };
}

function extractAgyStepKey(
  stepSources: Json[],
  topEvent?: Json,
): { key: string; kind: 'id' | 'index' | 'anon'; stepIndex: number | undefined; conflict: boolean } {
  let strId = '';
  let strConflict = false;
  const collectStrId = (val: unknown): void => {
    if (val === undefined || val === null) return;
    if (typeof val === 'string') {
      const trimmed = val.trim();
      if (!trimmed) return;
      if (!strId) strId = trimmed;
      else if (strId !== trimmed) strConflict = true;
    } else {
      strConflict = true;
    }
  };

  let foundIdx: number | undefined;
  let idxConflict = false;
  const collectIdx = (val: unknown): void => {
    if (val === undefined || val === null) return;
    const n = nonNegInt(val);
    if (n === undefined) {
      idxConflict = true;
      return;
    }
    if (foundIdx === undefined) foundIdx = n;
    else if (foundIdx !== n) idxConflict = true;
  };

  for (const src of stepSources) {
    collectStrId(src.step_id);
    collectStrId(src.id);
    collectIdx(src.step_index);
    collectIdx(src.index);
  }
  if (topEvent) {
    collectStrId(topEvent.step_id);
    collectIdx(topEvent.step_index);
  }

  const explicitConflict = strConflict || idxConflict;
  if (strId) return { key: `id:${strId}`, kind: 'id', stepIndex: foundIdx, conflict: explicitConflict };
  if (foundIdx !== undefined) {
    return { key: `idx:${String(foundIdx)}`, kind: 'index', stepIndex: foundIdx, conflict: explicitConflict };
  }
  if (explicitConflict) return { key: '', kind: 'anon', stepIndex: undefined, conflict: true };

  if (stepSources.length === 0 && topEvent) {
    collectIdx(topEvent.index);
    if (foundIdx !== undefined) {
      return { key: `idx:${String(foundIdx)}`, kind: 'index', stepIndex: foundIdx, conflict: idxConflict };
    }
    if (idxConflict) return { key: '', kind: 'anon', stepIndex: undefined, conflict: true };
    const topId = typeof topEvent.id === 'string' ? topEvent.id.trim() : '';
    if (topId) return { key: `id:${topId}`, kind: 'id', stepIndex: undefined, conflict: false };
    return { key: '', kind: 'anon', stepIndex: undefined, conflict: false };
  }

  return { key: '', kind: 'anon', stepIndex: undefined, conflict: false };
}

function pathsEquivalent(a: string, b: string, cwd: string): boolean {
  if (a === b) return true;
  if (!a || !b) return false;
  return path.resolve(cwd, a) === path.resolve(cwd, b);
}

function extractAgyStepTargetPath(sources: Json[], cwd: string): { targetPath: string; conflict: boolean } {
  const containers: Json[] = [];
  const pushObj = (v: unknown): void => {
    if (v && typeof v === 'object' && !Array.isArray(v)) containers.push(v as Json);
  };
  for (const src of sources) {
    containers.push(src);
    pushObj(src.parameters);
    pushObj(src.input);
    pushObj(src.args);
    pushObj(src.arguments);
    for (const infoKey of ['tool_info', 'toolInfo']) {
      const info = src[infoKey];
      if (info && typeof info === 'object' && !Array.isArray(info)) {
        const infoObj = info as Json;
        containers.push(infoObj);
        pushObj(infoObj.parameters);
        pushObj(infoObj.input);
        pushObj(infoObj.args);
        pushObj(infoObj.arguments);
      }
    }
  }
  let found = '';
  for (const c of containers) {
    for (const k of AGY_TARGET_PATH_KEYS) {
      const v = c[k];
      if (typeof v !== 'string') continue;
      const trimmed = v.trim();
      if (!trimmed) continue;
      if (!found) found = trimmed;
      else if (!pathsEquivalent(found, trimmed, cwd)) return { targetPath: '', conflict: true };
    }
  }
  return { targetPath: found, conflict: false };
}

// 仅在工具步骤 ERROR 事件的白名单原生错误字段内提取执行前 read_file 权限规则阻断证据；
// 绝不读取模型正文、回复、思考、result 文本、tool output/args 或任意非错误字段。
function extractAgyReadFilePreExecDeny(sources: Json[]): { matchedPath: string; conflict: boolean } {
  const errorContainers: Json[] = [];
  for (const src of sources) {
    errorContainers.push(src);
    for (const infoKey of ['tool_info', 'toolInfo']) {
      const info = src[infoKey];
      if (info && typeof info === 'object' && !Array.isArray(info)) {
        errorContainers.push(info as Json);
      }
    }
  }
  const candidates: string[] = [];
  const seen = new Set<Json>();
  const collectFromErrorObj = (node: Json, depth: number): void => {
    if (seen.has(node) || depth > 2) return;
    seen.add(node);
    for (const k of AGY_STEP_ERROR_NESTED_TEXT_KEYS) {
      const v = node[k];
      if (typeof v === 'string' && v.trim()) candidates.push(v);
    }
    if (depth >= 2) return;
    for (const k of AGY_STEP_ERROR_NESTED_OBJ_KEYS) {
      const child = node[k];
      if (child && typeof child === 'object' && !Array.isArray(child)) {
        collectFromErrorObj(child as Json, depth + 1);
      }
    }
  };
  for (const container of errorContainers) {
    for (const key of AGY_STEP_ERROR_DIRECT_KEYS) {
      const val = container[key];
      if (typeof val === 'string' && val.trim()) {
        candidates.push(val);
      } else if (val && typeof val === 'object' && !Array.isArray(val)) {
        collectFromErrorObj(val as Json, 1);
      }
    }
  }
  let matchedPath = '';
  for (const text of candidates) {
    const p = matchAgyReadFilePreExecDeny(text.trim());
    if (!p) continue;
    if (!matchedPath) matchedPath = p;
    else if (matchedPath !== p) return { matchedPath: '', conflict: true };
  }
  return { matchedPath, conflict: false };
}

function normalizeToolId(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) return '';
  const m = TOOL_ID_RE.exec(trimmed);
  return m ? m[1]!.toLowerCase() : '';
}

function extractToolIdFromValue(val: unknown): string {
  if (typeof val === 'string') return normalizeToolId(val);
  if (!val || typeof val !== 'object' || Array.isArray(val)) return '';
  const nested = val as Json;
  let found = '';
  for (const nk of ['tool_name', 'toolName', 'name']) {
    const nv = nested[nk];
    if (typeof nv !== 'string' || !nv.trim()) continue;
    const parsed = normalizeToolId(nv);
    if (!parsed) return '';
    if (found && found !== parsed) return '';
    found = parsed;
  }
  return found;
}

function extractAgyStepToolName(sources: Json[], stepType: string): { name: string; conflict: boolean } {
  let found = '';
  for (const src of sources) {
    for (const key of ['tool_name', 'toolName', 'tool', 'tool_call', 'tool_info', 'toolInfo']) {
      const val = src[key];
      if (val === undefined || val === null) continue;
      if (typeof val === 'string') {
        const trimmed = val.trim();
        if (!trimmed) {
          if (key === 'tool_name' || key === 'toolName') return { name: '', conflict: true };
          continue;
        }
        const parsed = normalizeToolId(trimmed);
        if (!parsed) return { name: '', conflict: true };
        if (found && found !== parsed) return { name: '', conflict: true };
        found = parsed;
      } else if (typeof val === 'object' && !Array.isArray(val)) {
        const nested = val as Json;
        const nameKeys = ['tool_name', 'toolName', 'name'];
        const hasAnyNameProp = nameKeys.some((nk) => nested[nk] !== undefined && nested[nk] !== null);
        if (!hasAnyNameProp) continue;
        for (const nk of nameKeys) {
          const nv = nested[nk];
          if (nv === undefined || nv === null) continue;
          if (typeof nv !== 'string' || !nv.trim()) return { name: '', conflict: true };
        }
        const parsed = extractToolIdFromValue(nested);
        if (!parsed) return { name: '', conflict: true };
        if (found && found !== parsed) return { name: '', conflict: true };
        found = parsed;
      } else {
        return { name: '', conflict: true };
      }
    }
  }
  if (!found && stepType) {
    const stripped = stepType.replace(/^cortex_step_type_/, '');
    if (READ_ONLY_TOOL_NAMES.has(stripped)) found = stripped;
  }
  return { name: found, conflict: false };
}

function extractDeniedActionTool(item: unknown): string {
  if (typeof item === 'string') return normalizeToolId(item);
  if (!item || typeof item !== 'object' || Array.isArray(item)) return '';
  const o = item as Json;
  const status = str(o.status).trim().toLowerCase();
  if (status && !isAgyDeniedStatus(status)) return '';
  let found = '';
  for (const key of ['tool_name', 'toolName', 'tool', 'name']) {
    const val = o[key];
    if (val === undefined || val === null) continue;
    if (typeof val === 'string') {
      if (!val.trim()) continue;
    } else if (typeof val === 'object' && !Array.isArray(val)) {
      const nested = val as Json;
      const hasNameField = ['tool_name', 'toolName', 'name'].some(
        (nk) => typeof nested[nk] === 'string' && (nested[nk] as string).trim() !== '',
      );
      if (!hasNameField) continue;
    }
    const parsed = extractToolIdFromValue(val);
    if (!parsed) return '';
    if (found && found !== parsed) return '';
    found = parsed;
  }
  if (found) return found;
  let fallback = '';
  for (const key of ['permission', 'rule', 'action']) {
    const val = o[key];
    if (val === undefined || val === null) continue;
    if (typeof val === 'string' && !val.trim()) continue;
    const parsed = extractToolIdFromValue(val);
    if (!parsed) return '';
    if (fallback && fallback !== parsed) return '';
    fallback = parsed;
  }
  return fallback;
}

function isAgyErrorStepType(stepType: string): boolean {
  return stepType === 'error_message' || stepType === 'cortex_step_type_error_message';
}

function extractSafeResetTime(text: string): string {
  const m = RESET_TIME_TEXT_RE.exec(text);
  if (!m) return '';
  return scrub(m[1]!.trim()).slice(0, 64);
}

// 仅检查 agy 错误元数据字段（绝不读取 response、正文、prompt 或工具输出）。
function inspectAgyErrorMetadata(
  sources: Json[],
  allowTopMessage: boolean,
): {
  quota5h: boolean;
  quotaExhausted: boolean;
  quotaResetAt: string;
  authError: boolean;
  rejected: boolean;
  summary: string;
} {
  const queue: { node: Json; depth: number; topLevel: boolean }[] = sources.map((node) => ({
    node,
    depth: 0,
    topLevel: true,
  }));
  const seen = new Set<Json>();
  let quota5h = false;
  let quotaExhausted = false;
  let quotaResetAt = '';
  let authError = false;
  let rejected = false;
  let quotaSummary = '';
  let firstSummary = '';
  while (queue.length > 0) {
    const current = queue.shift()!;
    if (seen.has(current.node) || current.depth > 4) continue;
    seen.add(current.node);
    if (explicitProviderFiveHourQuota(current.node)) {
      quota5h = true;
      quotaExhausted = true;
    }
    const statusCode = num(current.node.status) ?? num(current.node.status_code);
    const errCode = [current.node.code, current.node.type, current.node.error_code]
      .map(str)
      .map((v) => v.trim().toLowerCase())
      .filter(Boolean);
    if (
      errCode.some((c) =>
        ['quota_exceeded', 'insufficient_quota', 'usage_limit_exceeded', 'resource_exhausted'].includes(c),
      )
    ) {
      quotaExhausted = true;
    }
    if (
      errCode.some((c) =>
        ['authentication_error', 'unauthenticated', 'unauthorized', 'invalid_api_key', 'token_expired'].includes(c),
      ) ||
      statusCode === 401
    ) {
      authError = true;
    }
    if (
      errCode.some((c) =>
        ['permission_denied', 'policy_violation', 'content_policy', 'forbidden', 'access_denied'].includes(c),
      )
    ) {
      rejected = true;
    }
    const resetField = [current.node.reset_at, current.node.resetAt, current.node.quota_reset_at]
      .map(str)
      .find((v) => /^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}/.test(v.trim()));
    if (resetField && !quotaResetAt) quotaResetAt = scrub(resetField.trim()).slice(0, 64);

    for (const key of AGY_ERROR_TEXT_KEYS) {
      if (current.topLevel && !allowTopMessage && (key === 'message' || key === 'reason' || key === 'detail')) {
        continue;
      }
      const val = current.node[key];
      if (typeof val !== 'string') continue;
      const trimmed = val.trim();
      if (!trimmed) continue;
      if (!firstSummary) firstSummary = trimmed;
      if (AGY_QUOTA_5H_TEXT_RE.test(trimmed)) {
        quota5h = true;
        quotaExhausted = true;
        if (!quotaSummary) quotaSummary = trimmed;
      } else if (QUOTA_EXHAUSTED_TEXT_RE.test(trimmed)) {
        quotaExhausted = true;
        if (!quotaSummary) quotaSummary = trimmed;
      }
      if (AUTH_ERROR_TEXT_RE.test(trimmed)) {
        authError = true;
      }
      if (REJECTED_ERROR_TEXT_RE.test(trimmed)) {
        rejected = true;
      }
      if (!quotaResetAt) {
        const parsedReset = extractSafeResetTime(trimmed);
        if (parsedReset) quotaResetAt = parsedReset;
      }
    }
    if (current.depth >= 4) continue;
    for (const key of AGY_ERROR_OBJECT_KEYS) {
      const child = current.node[key];
      if (child && typeof child === 'object' && !Array.isArray(child)) {
        queue.push({ node: child as Json, depth: current.depth + 1, topLevel: false });
      }
    }
  }
  const chosen = quotaSummary || firstSummary;
  return {
    quota5h,
    quotaExhausted,
    quotaResetAt,
    authError,
    rejected,
    summary: chosen ? scrub(chosen).slice(0, 500) : '',
  };
}

function inspectClaudeFailureMetadata(
  o: Json,
  finalText: string,
): { quotaExhausted: boolean; quotaResetAt: string; authError: boolean; rejected: boolean } {
  const meta = inspectAgyErrorMetadata([o, obj(o.error)], false);
  let quotaExhausted = meta.quotaExhausted;
  let quotaResetAt = meta.quotaResetAt;
  let authError = meta.authError;
  let rejected = meta.rejected;
  const trimmed = finalText.trim();
  if (trimmed) {
    if (QUOTA_EXHAUSTED_TEXT_RE.test(trimmed)) quotaExhausted = true;
    if (!quotaResetAt) {
      const extracted = extractSafeResetTime(trimmed);
      if (extracted) quotaResetAt = extracted;
    }
    if (AUTH_ERROR_TEXT_RE.test(trimmed) || /\bAPI Error:\s*401\b/i.test(trimmed)) authError = true;
    if (REJECTED_ERROR_TEXT_RE.test(trimmed) || /\bAPI Error:\s*403\b/i.test(trimmed)) rejected = true;
  }
  return { quotaExhausted, quotaResetAt, authError, rejected };
}

function matchesClaudeQuota5hResult(text: string): boolean {
  const m = CLAUDE_QUOTA_5H_RESULT_RE.exec(text.replace(/[\r\n]+$/, ''));
  if (!m) return false;
  const [y, mo, d] = m[1]!.split('-').map(Number);
  const [hh, mm, ssRaw] = m[2]!.split(':');
  const ss = Number(ssRaw!.split('.')[0]);
  if (Number(hh!) > 23 || Number(mm!) > 59 || ss > 59) return false;
  const checkDate = new Date(Date.UTC(y!, mo! - 1, d!));
  if (checkDate.getUTCFullYear() !== y || checkDate.getUTCMonth() !== mo! - 1 || checkDate.getUTCDate() !== d) {
    return false;
  }
  const timeForIso = m[2]!.replace(/(\.\d{3})\d+$/, '$1');
  const rawOff = m[3]!;
  if (rawOff === 'Z') {
    return Number.isFinite(Date.parse(`${m[1]!}T${timeForIso}Z`));
  }
  const normOff = rawOff.length === 5 ? `${rawOff.slice(0, 3)}:${rawOff.slice(3)}` : rawOff;
  const offH = Number(normOff.slice(1, 3));
  const offM = Number(normOff.slice(4, 6));
  if (offH > 18 || offM > 59 || (offH === 18 && offM > 0)) return false;
  return Number.isFinite(Date.parse(`${m[1]!}T${timeForIso}${normOff}`));
}

// 只提取工作区内的文件名/相对路径；不保存输入明细与文件内容。
function toolPath(src: Json, cwd: string): string {
  for (const key of ['file_path', 'filePath', 'path', 'notebook_path', 'target_file']) {
    const v = str(src[key]);
    if (!v) continue;
    const abs = v.startsWith('/') ? v : path.join(cwd, v);
    const rel = path.relative(cwd, abs);
    if (rel && !rel.startsWith('..') && !path.isAbsolute(rel)) return rel;
  }
  return '';
}

// 只读取本机帮助，不传任务或提示，也不把不支持无工具模式的旧客户端改为普通会话。
function supportsMcodeDesign(l: Launch): boolean {
  const help = spawnSync(l.bin, ['exec', '--help'], {
    encoding: 'utf8',
    shell: false,
    timeout: 10_000,
    maxBuffer: 128 * 1024,
    env: clientSpawnEnv(l),
  });
  if (help.status !== 0 || !help.stdout) return false;
  // 只看同一层级的选项。缩进更深的说明即使带有连字符或命令示例，仍属于当前选项。
  const lines = help.stdout.split(/\r?\n/);
  const start = lines.findIndex((line) => /^(?:-\w,\s*)?--mode\s+<mode>(?:\s|$)/.test(line.trimStart()));
  if (start < 0) return false;
  const column = lines[start].search(/\S/);
  const hasStepLimit = lines.some((line) =>
    line.search(/\S/) === column && /^(?:-\w,\s*)?--max-steps\s+<count>(?:\s|$)/.test(line.trimStart()),
  );
  if (!hasStepLimit) return false;
  for (let i = start; i < lines.length; i++) {
    const line = lines[i];
    if (!line.trim()) continue;
    if (i > start && line.search(/\S/) <= column) break;
    if (/\blightweight\b/.test(line)) return true;
  }
  return false;
}

// 只返回参数数组；可执行文件由 runClient 的 spawn(l.bin, ...) 提供，绝不重复塞入。
export function buildArgv(l: Launch): string[] {
  if (l.client === 'claude') {
    // 所有 Claude 复核维持单轮只读禁工具、禁 MCP、免持久化；是否严格核验并生成回执由 strictReview === true 决定。
    const args =
      l.stage === 'review'
        ? [
            '-p',
            '--restricted',
            '--setting-sources',
            'user',
            '--strict-mcp-config',
            '--no-session-persistence',
            '--disable-slash-commands',
            '--permission-mode',
            'dontAsk',
            '--tools',
            '',
            '--max-turns',
            '1',
            '--verbose',
            '--output-format',
            'stream-json',
          ]
        : l.autonomous && l.stage === 'develop'
          ? [
              '-p',
              '--restricted',
              '--setting-sources',
              'user',
              '--strict-mcp-config',
              '--no-session-persistence',
              '--disable-slash-commands',
              '--permission-mode',
              'acceptEdits',
              '--tools',
              'Read,Edit,Write,Glob,Grep',
              '--verbose',
              '--output-format',
              'stream-json',
            ]
          : ['-p', '--output-format', 'stream-json', '--verbose'];
    // 仅显式传入时透传；未传时不添加默认模型，也不改变原有参数。
    if (l.model) args.push('--model', l.model);
    if (l.autonomous === true && l.stage === 'review' && l.strictReview === true && l.model === GLM_REVIEW_MODEL) {
      args.push('--effort', 'low');
    }
    return args;
  }
  if (l.client === 'mcode') {
    return [
      'exec',
      '--input',
      '-',
      '--output-format',
      'stream-json',
      '--model',
      MCODE_M4_CLI_MODEL,
      '--advisor',
      'off',
      ...(l.autonomous === true && l.stage === 'design'
        ? ['--mode', 'lightweight', '--max-steps', '1']
        : ['--permission', 'smart']),
      '--no-ptc',
    ];
  }
  const designReadOnly = l.autonomous === true && l.stage === 'design';
  const developRestricted = l.autonomous === true && l.stage === 'develop';
  const args = [
    '--no-server',
    '--sandbox',
    '--mode',
    'accept-edits',
    '--disable-slash-commands',
    '--input-format',
    'stream-json',
    '--output-format',
    'stream-json',
  ];
  if (l.model) args.push('--model', l.model);
  // 复核与自主设计固定使用内置禁工具配置，自主开发固定使用内置禁命令/网络/mcp配置，均忽略任何外部传入的 settings。
  if (l.stage === 'review' || designReadOnly) args.push('--settings', REVIEW_SETTINGS);
  else if (developRestricted) args.push('--settings', AUTONOMOUS_DEVELOP_SETTINGS);
  return args;
}

export function buildStdin(l: Launch): string {
  if (l.client === 'agy') {
    return JSON.stringify({ event: 'user', message: { content: l.prompt } }) + '\n';
  }
  return l.prompt;
}

function mcodeModelMatches(requested: string, actual: string): boolean {
  if (!actual) return false;
  if (!requested) return true;
  if (actual === requested) return true;
  return requested === MCODE_M4_CLI_MODEL && actual === MCODE_M4_RECEIPT_MODEL;
}

function mcodeModelsConsistent(a: string, b: string): boolean {
  if (!a || !b || a === b) return true;
  const isM4 = (v: string): boolean => v === MCODE_M4_CLI_MODEL || v === MCODE_M4_RECEIPT_MODEL;
  return isM4(a) && isM4(b);
}

// 仅对自主 Kimi 开发精确放行已知的 assistant 模型别名；任何复核与其他模型矛盾一律不放宽。
function claudeAssistantModelMatches(expected: string, assistantModel: string, l: Launch): boolean {
  if (assistantModel === expected) return true;
  return (
    l.client === 'claude' &&
    l.autonomous === true &&
    l.stage === 'develop' &&
    l.model === KIMI_DEVELOP_MODEL &&
    expected === KIMI_DEVELOP_MODEL &&
    assistantModel === KIMI_DEVELOP_ASSISTANT_ALIAS
  );
}

// 仅检查失败事件上的显式供应商限流字段，绝不递归遍历任意流事件或正文/工具内容。
// 必须同时有供应商限流失败、明确 5h 窗口和已耗尽标记；状态码 429 单独不构成证据。
function explicitProviderFiveHourQuota(o: Json): boolean {
  const err = obj(o.error);
  const candidates: Json[] = [
    o,
    err,
    obj(err.details),
    obj(err.quota),
    obj(err.rate_limit),
    obj(o.quota),
    obj(o.rate_limit),
  ];
  let failure = false;
  let window = false;
  let exhausted = false;
  for (const item of candidates) {
    const code = [item.code, item.type, item.error_code]
      .map(str)
      .map((v) => v.toLowerCase())
      .find((v) => ['rate_limit_error', 'rate_limit_exceeded', 'quota_exceeded'].includes(v));
    if (code !== undefined || item.status === 429 || item.status_code === 429) failure = true;
    const windowValue = [item.limit_window_seconds, item.rate_limit_window_seconds, item.window_seconds].find(
      (v) => v === 18000,
    );
    const windowText = [item.limit_window, item.rate_limit_window, item.window].map(str).map((v) => v.toLowerCase());
    if (windowValue !== undefined || windowText.some((v) => v === '5h' || v === '5h0m0s')) window = true;
    if (
      item.remaining === 0 ||
      item.rate_limit_remaining === 0 ||
      item.limit_exceeded === true ||
      code === 'quota_exceeded'
    ) {
      exhausted = true;
    }
  }
  return failure && window && exhausted;
}

type AgyToolStep = {
  idKind: 'id' | 'index' | 'anon';
  stepIndex: number | undefined;
  idConflict: boolean;
  toolName: string;
  toolConflict: boolean;
  statusConflict: boolean;
  targetPath: string;
  targetPathConflict: boolean;
  executed: boolean;
  enteredRunning: boolean;
  denied: boolean;
  sawActive: boolean;
  activeHadReadFile: boolean;
  activeMissingReadFile: boolean;
  sawError: boolean;
  errorHadReadFile: boolean;
  sawSuccess: boolean;
  sawOtherRunning: boolean;
  afterTerminalTransition: boolean;
  preExecReadFileDenyPath: string;
  preExecDenyConflict: boolean;
  finalStatus: string;
  finalPhase: AgyStepPhase;
  eventCount: number;
  lastStepSeq: number;
};

type State = {
  quota5hSignal: boolean;
  quotaExhaustedSignal: boolean;
  quotaResetAt: string;
  authErrorSignal: boolean;
  rejectedSignal: boolean;
  agyStepQuota5h: boolean;
  agyStepQuotaExhausted: boolean;
  agyStepAuthError: boolean;
  agyStepRejected: boolean;
  agyErrorText: string;
  syntheticApiError: boolean;
  terminal: string;
  terminals: number;
  inits: number;
  initModel: string;
  initSessionId: string;
  resultModel: string;
  assistantModel: string;
  assistantSessionId: string;
  modelConflict: boolean;
  sessionConflict: boolean;
  dupTerminal: boolean;
  statusOk: boolean;
  isError: boolean;
  isErrorOk: boolean;
  statusText: string;
  sessionId: string;
  model: string;
  tokens: Tokens;
  usage: Json;
  usageOk: boolean;
  finalText: string;
  msgBuf: Map<string, string>;
  toolSeen: Set<string>;
  msgSeen: Set<string>;
  tools: number;
  denied: number;
  stepDenied: number;
  deniedActionsOk: boolean;
  deniedActions: number;
  agyStepSeq: number;
  agyUnexpectedStep: boolean;
  agyToolSteps: Map<string, AgyToolStep>;
  agyAnonToolSeq: number;
  agyUnknownDeniedSteps: number;
  agyDeniedActionTools: string[];
  agyDeniedActionsAllReadOnly: boolean;
  turns: number;
};

function newState(): State {
  return {
    quota5hSignal: false,
    quotaExhaustedSignal: false,
    quotaResetAt: '',
    authErrorSignal: false,
    rejectedSignal: false,
    agyStepQuota5h: false,
    agyStepQuotaExhausted: false,
    agyStepAuthError: false,
    agyStepRejected: false,
    agyErrorText: '',
    syntheticApiError: false,
    terminal: '',
    terminals: 0,
    inits: 0,
    initModel: '',
    initSessionId: '',
    resultModel: '',
    assistantModel: '',
    assistantSessionId: '',
    modelConflict: false,
    sessionConflict: false,
    dupTerminal: false,
    statusOk: false,
    isError: false,
    isErrorOk: false,
    statusText: '',
    sessionId: '',
    model: '',
    tokens: unknownTokens(),
    usage: {},
    usageOk: false,
    finalText: '',
    msgBuf: new Map<string, string>(),
    toolSeen: new Set<string>(),
    msgSeen: new Set<string>(),
    tools: 0,
    denied: 0,
    stepDenied: 0,
    deniedActionsOk: false,
    deniedActions: 0,
    agyStepSeq: 0,
    agyUnexpectedStep: false,
    agyToolSteps: new Map<string, AgyToolStep>(),
    agyAnonToolSeq: 0,
    agyUnknownDeniedSteps: 0,
    agyDeniedActionTools: [],
    agyDeniedActionsAllReadOnly: true,
    turns: 0, // 绝不默认 1：严格复核只认真实终态字段
  };
}

function emitPublicText(text: string, emit: Emit): void {
  const clean = scrub(text);
  for (let at = 0; at < clean.length; ) {
    let end = Math.min(at + 3800, clean.length);
    if (end < clean.length) {
      const newline = clean.lastIndexOf('\n', end);
      if (newline > at) end = newline + 1;
    }
    emit({ type: 'message', title: '公开回复', body: clean.slice(at, end) });
    at = end;
  }
}

function onClaude(o: Json, st: State, emit: Emit, l: Launch): void {
  const type = str(o.type);
  if (type === 'system') {
    if (str(o.subtype) !== 'init') return;
    st.inits += 1;
    const topModel = str(o.model);
    const nestedModel = str(obj(o.init).model);
    if (topModel && nestedModel && topModel !== nestedModel) st.modelConflict = true;
    const model = topModel || nestedModel;
    const topSession = str(o.session_id);
    const nestedSession = str(obj(o.init).session_id);
    if (topSession && nestedSession && topSession !== nestedSession) st.sessionConflict = true;
    const sessionId = topSession || nestedSession;
    if (st.initModel && model && st.initModel !== model) st.modelConflict = true;
    if (st.assistantModel && model && !claudeAssistantModelMatches(model, st.assistantModel, l)) st.modelConflict = true;
    if (st.initSessionId && sessionId && st.initSessionId !== sessionId) st.sessionConflict = true;
    if (!st.initModel) st.initModel = model;
    if (!st.initSessionId) st.initSessionId = sessionId;
    if (model && !st.model) st.model = model;
    return;
  }
  if (type === 'stream_event') return; // 增量块不展示：不显示思考、不重复拼接
  if (type === 'error') {
    const errSession = str(o.session_id);
    if (errSession && st.initSessionId && errSession !== st.initSessionId) st.sessionConflict = true;
    // type=error 属于中间事件，绝不据此识别 5h 限额；只认唯一可信失败 result 终态。
    return;
  }
  if (type === 'assistant') {
    const assistantSession = str(o.session_id);
    if (assistantSession) {
      if (st.initSessionId && assistantSession !== st.initSessionId) st.sessionConflict = true;
      if (st.assistantSessionId && assistantSession !== st.assistantSessionId) st.sessionConflict = true;
      st.assistantSessionId = assistantSession;
    }
    const msg = obj(o.message);
    const assistantModel = str(msg.model);
    if (assistantModel) {
      if (assistantModel === '<synthetic>' && (o.isApiErrorMessage === true || str(o.error) !== '')) {
        st.syntheticApiError = true;
      } else {
        if (st.assistantModel && st.assistantModel !== assistantModel) st.modelConflict = true;
        st.assistantModel = assistantModel;
        if (st.initModel && !claudeAssistantModelMatches(st.initModel, assistantModel, l)) st.modelConflict = true;
      }
    }
    for (const [contentIndex, raw] of arr(msg.content).entries()) {
      const item = obj(raw);
      const kind = str(item.type);
      const blockId = str(item.id);
      if (kind === 'text') {
        const text = str(item.text);
        if (!text) continue;
        const key = `text|${str(msg.id)}|${blockId}|${digest(text)}`;
        if (st.msgSeen.has(key)) continue;
        st.msgSeen.add(key);
        emitPublicText(text, emit);
      } else if (kind === 'tool_use' || kind === 'server_tool_use' || kind === 'mcp_tool_use') {
        const key = `tool|${kind}|${blockId || `${str(msg.id)}|${contentIndex}|${str(item.name)}`}`;
        if (st.msgSeen.has(key)) continue;
        st.msgSeen.add(key);
        st.tools += 1;
        emit({ type: 'tool', title: `工具 ${str(item.name) || '未知'}`, body: toolPath(obj(item.input), l.cwd) });
      }
      // thinking 等其它块一律忽略
    }
    return;
  }
  if (type !== 'result') return;
  st.terminals += 1;
  if (st.terminal) {
    // 重复终态：必须判失败，绝不双计 tokens。
    st.dupTerminal = true;
    return;
  }
  st.terminal = 'result';
  const subtype = str(o.subtype);
  st.isError = o.is_error === true;
  st.isErrorOk = o.is_error === false;
  st.statusText = subtype;
  st.statusOk = subtype === 'success' && (o.is_error === false || o.is_error === undefined);
  st.sessionId = str(o.session_id);
  if (
    (st.initSessionId && st.sessionId && st.initSessionId !== st.sessionId) ||
    (st.assistantSessionId && st.sessionId && st.assistantSessionId !== st.sessionId)
  ) {
    st.sessionConflict = true;
  }
  st.finalText = str(o.result);
  if (st.isError) {
    if (
      (subtype === 'success' || subtype === '' || subtype.startsWith('error')) &&
      matchesClaudeQuota5hResult(st.finalText)
    ) {
      st.quota5hSignal = true;
      st.quotaExhaustedSignal = true;
      const reset = extractSafeResetTime(st.finalText);
      if (reset) st.quotaResetAt = reset;
    } else if (explicitProviderFiveHourQuota(o)) {
      st.quota5hSignal = true;
      st.quotaExhaustedSignal = true;
    }
    const failMeta = inspectClaudeFailureMetadata(o, st.finalText);
    if (failMeta.quotaExhausted) st.quotaExhaustedSignal = true;
    if (failMeta.quotaResetAt && !st.quotaResetAt) st.quotaResetAt = failMeta.quotaResetAt;
    if (failMeta.authError) st.authErrorSignal = true;
    if (failMeta.rejected) st.rejectedSignal = true;
  }
  const resultModel = str(o.model);
  if (o.modelUsage !== undefined && o.modelUsage !== null && (typeof o.modelUsage !== 'object' || Array.isArray(o.modelUsage))) {
    st.modelConflict = true;
  }
  const rawModelUsage = obj(o.modelUsage);
  const rawUsageKeys = Object.keys(rawModelUsage);
  const usageModels = rawUsageKeys.filter((name) => name.trim() !== '');
  const hasBlankUsageKey = rawUsageKeys.length !== usageModels.length;
  const usageModel = usageModels.length === 1 ? usageModels[0]! : '';
  st.resultModel = resultModel || usageModel;
  if (
    hasBlankUsageKey ||
    usageModels.length > 1 ||
    (!!resultModel && !!usageModel && resultModel !== usageModel) ||
    (!!st.initModel && !!st.resultModel && st.initModel !== st.resultModel) ||
    (!!st.assistantModel && !!st.resultModel && !claudeAssistantModelMatches(st.resultModel, st.assistantModel, l))
  ) {
    st.modelConflict = true;
  }
  // 终态模型优先用于展示；严格复核还会逐项核对 init、assistant、result 与 modelUsage，冲突一律拒绝。
  if (st.resultModel) st.model = st.resultModel;
  for (const entryRaw of Object.values(rawModelUsage)) {
    const entry = obj(entryRaw);
    const ws = nonNegInt(entry.webSearchRequests);
    const wf = nonNegInt(entry.webFetchRequests);
    const muServer = countServerTools(entry.server_tool_use);
    const badWs = entry.webSearchRequests !== undefined && entry.webSearchRequests !== null && ws === undefined;
    const badWf = entry.webFetchRequests !== undefined && entry.webFetchRequests !== null && wf === undefined;
    if (muServer < 0 || badWs || badWf) {
      st.tools = Math.max(st.tools, 1);
    } else {
      const usedServer = (ws ?? 0) + (wf ?? 0) + muServer;
      if (usedServer > 0) st.tools = Math.max(st.tools, usedServer);
    }
  }
  const turns = nonNegInt(o.num_turns);
  if (turns !== undefined) {
    st.turns = turns;
  } else if (o.num_turns !== undefined) {
    st.turns = -1;
  }
  const denials = o.permission_denials;
  if (Array.isArray(denials)) {
    st.deniedActionsOk = true;
    st.deniedActions = denials.length;
  } else {
    // Claude 严格复核必须提供 permission_denials 数组，缺失或非数组不能当作零拒绝。
    st.deniedActionsOk = false;
    const denialNum = num(denials);
    st.deniedActions = denialNum !== undefined && denialNum > 0 ? Math.ceil(denialNum) : 0;
  }
  st.denied = st.deniedActions;
  const usage = obj(o.usage);
  const usageServerTools = countServerTools(usage.server_tool_use);
  if (usageServerTools < 0) {
    st.tools = Math.max(st.tools, 1);
  } else if (usageServerTools > 0) {
    st.tools = Math.max(st.tools, usageServerTools);
  }
  const input = nonNegInt(usage.input_tokens);
  const output = nonNegInt(usage.output_tokens);
  const cacheRead = nonNegInt(usage.cache_read_input_tokens);
  const cacheCreation = nonNegInt(usage.cache_creation_input_tokens);
  const cleanUsage: Json = {};
  if (input !== undefined) cleanUsage.input_tokens = input;
  if (output !== undefined) cleanUsage.output_tokens = output;
  if (cacheRead !== undefined) cleanUsage.cache_read_input_tokens = cacheRead;
  if (cacheCreation !== undefined) cleanUsage.cache_creation_input_tokens = cacheCreation;
  st.usage = cleanUsage;
  // 非零错误终态同样记录真实用量；字段缺失记未知，绝不补零，也不阻断 Claude 原生复核登记。
  if (input !== undefined && output !== undefined && cacheRead !== undefined && cacheCreation !== undefined) {
    st.tokens = knownTokens({ input, output, cacheRead, cacheCreation, cacheIncluded: false, note: '四项相加' });
  } else {
    st.tokens = unknownTokens('终态缺少 usage 字段');
  }
  st.usageOk = st.tokens.known;
}

function m4TokenCount(value: unknown): number | null {
  const count = typeof value === 'string' && /^\d+$/.test(value) ? Number(value) : value;
  return typeof count === 'number' && Number.isSafeInteger(count) && count >= 0 ? count : null;
}

function m4Tokens(usage: Json, total: number): Tokens {
  // totalTokens 已含缓存。只有四项守恒时，才能把 inputTokens 解释为普通输入。
  const raw = [
    usage.inputTokens ?? usage.input_tokens,
    usage.outputTokens ?? usage.output_tokens,
    usage.cacheReadTokens ?? usage.cache_read_tokens,
    usage.cacheWriteTokens ?? usage.cache_write_tokens,
  ];
  const counts = raw.map(m4TokenCount);
  const [input, output, cacheRead, cacheCreation] = counts;
  const tokens: Tokens = {
    known: true, total, input: null, output: null, cacheRead: null, cacheCreation: null, cacheIncluded: false, note: '',
  };
  if (raw.some((v, i) => v != null && counts[i] === null)) {
    return { ...tokens, breakdownStatus: 'CONFLICT', note: 'M4 细分字段异常，仅采信总计' };
  }
  if (input === null || output === null || cacheRead === null || cacheCreation === null) {
    return { ...tokens, breakdownStatus: 'MISSING', note: 'M4 缺少细分字段，仅采信总计' };
  }
  if (input + output + cacheRead + cacheCreation !== total) {
    return { ...tokens, breakdownStatus: 'CONFLICT', note: 'M4 四项之和与总计不符，仅采信总计' };
  }
  return { ...tokens, input, output, cacheRead, cacheCreation, note: 'M4 输入不含缓存读，totalTokens 已含缓存读写，不重复相加' };
}

function onMcode(o: Json, st: State, emit: Emit, l: Launch): void {
  const type = str(o.type);
  if (type === 'model.replaced') {
    st.modelConflict = true;
    return;
  }
  if (type === 'exec.started') {
    st.inits += 1;
    const sessionId = str(o.sessionId);
    if (sessionId) st.initSessionId = sessionId;
    const model = str(obj(o.model).modelId);
    if (model) {
      if (st.initModel && !mcodeModelsConsistent(st.initModel, model)) st.modelConflict = true;
      if (!st.initModel) st.initModel = model;
      st.model = model;
    }
    return;
  }
  if (type === 'item.started' || type === 'item.updated' || type === 'item.completed') {
    const item = obj(o.item);
    const id = str(item.id);
    const kind = str(item.type);
    if (kind === 'agent_message') {
      const full = str(item.content);
      const delta = str(item.contentDelta);
      if (full) st.msgBuf.set(id, full);
      else if (delta) st.msgBuf.set(id, (st.msgBuf.get(id) ?? '') + delta);
      if (type === 'item.completed') {
        const text = full || st.msgBuf.get(id) || '';
        st.msgBuf.delete(id);
        if (text) emit({ type: 'message', title: '公开回复', body: text });
      }
      return;
    }
    if (kind === 'tool_call' && !st.toolSeen.has(id)) {
      st.toolSeen.add(id);
      st.tools += 1;
      const call = obj(item.toolCall);
      const name = str(call.name);
      const ref = toolPath(obj(call.input), l.cwd) || toolPath(obj(call.arguments), l.cwd);
      emit({ type: 'tool', title: `工具 ${name || '未知'}`, body: ref });
    }
    return;
  }
  if (type !== 'exec.completed') return; // turn.completed 等不累加
  st.terminals += 1;
  if (st.terminal) {
    // 重复终态：必须判失败，绝不双计 tokens。
    st.dupTerminal = true;
    return;
  }
  const r = obj(o.result);
  st.terminal = 'exec.completed';
  st.statusText = str(r.status);
  st.statusOk = st.statusText === 'succeeded';
  st.finalText = str(r.output);
  if (!st.statusOk) {
    const errSources: Json[] = [];
    for (const raw of [r.error, o.error]) {
      if (typeof raw === 'string' && raw.trim()) errSources.push({ error_message: raw.trim() });
      else if (raw && typeof raw === 'object' && !Array.isArray(raw)) errSources.push(raw as Json);
    }
    if (errSources.length === 0) {
      const msg = str(r.errorMessage) || str(r.message) || str(o.message);
      if (msg.trim()) errSources.push({ error_message: msg.trim() });
    }
    if (errSources.length > 0) {
      const mMeta = inspectAgyErrorMetadata(errSources, true);
      // 仅认失败终态的供应商错误字段。模型回复、工具内容及不完整的断流不推断为额度耗尽。
      const planExhausted = errSources.some((error) =>
        [error.code, error.error_code, error.status_code].some((code) => String(code) === '42212') ||
        [error.message, error.error_message].some((value) =>
          typeof value === 'string' && (/\b42212\b/.test(value) || /Token Plan.{0,20}(用量上限|额度已用完)/i.test(value)),
        ),
      );
      if (mMeta.quotaExhausted || planExhausted) st.quotaExhaustedSignal = true;
      if (mMeta.quotaResetAt && !st.quotaResetAt) st.quotaResetAt = mMeta.quotaResetAt;
      if (mMeta.authError) st.authErrorSignal = true;
      if (mMeta.rejected) st.rejectedSignal = true;
    }
  }
  if (r.modelReplacement || o.modelReplacement) st.modelConflict = true;
  const modelId = str(obj(r.model).modelId);
  if (modelId) {
    st.resultModel = modelId;
    if (st.initModel && !mcodeModelsConsistent(st.initModel, modelId)) st.modelConflict = true;
    st.model = modelId;
  }
  st.sessionId = str(r.sessionId);
  const envelopeSession = str(o.sessionId);
  if (envelopeSession && st.sessionId && envelopeSession !== st.sessionId) st.sessionConflict = true;
  if (st.initSessionId && st.sessionId && st.sessionId !== st.initSessionId) st.sessionConflict = true;
  const usage = obj(r.usage);
  const isM4 = [l.model, st.initModel, modelId].some(id => mcodeModelMatches(MCODE_M4_CLI_MODEL, id));
  const boundM4 = mcodeModelMatches(MCODE_M4_CLI_MODEL, modelId) && mcodeModelsConsistent(l.model, modelId)
    && !!st.sessionId && !st.sessionConflict && !st.modelConflict && st.inits <= 1;
  const total = isM4 ? m4TokenCount(usage.totalTokens) : num(usage.totalTokens);
  // 只有明确 usageIncomplete=false 且 usageTotalIncludesCacheRead=true 才认总量；否则一律未知。
  const incompleteOk = (r.usageIncomplete === false || o.usageIncomplete === false)
    && r.usageIncomplete !== true && o.usageIncomplete !== true;
  const includesCacheRead = (r.usageTotalIncludesCacheRead === true || o.usageTotalIncludesCacheRead === true)
    && r.usageTotalIncludesCacheRead !== false && o.usageTotalIncludesCacheRead !== false;
  if (!incompleteOk) st.tokens = unknownTokens('usageIncomplete 未明确为 false');
  else if (!includesCacheRead) st.tokens = unknownTokens('usageTotalIncludesCacheRead 未明确为 true');
  else if (total == null || !Number.isSafeInteger(total) || total < 0) st.tokens = unknownTokens('终态缺少有效的 totalTokens');
  else if (isM4 && !boundM4) st.tokens = unknownTokens('M4 终态的模型或会话无法核实');
  else if (isM4) st.tokens = m4Tokens(usage, total);
  else {
    st.tokens = knownTokens({
      total,
      input: num(usage.inputTokens) ?? num(usage.input_tokens),
      output: num(usage.outputTokens) ?? num(usage.output_tokens),
      cacheRead: num(usage.cacheReadTokens) ?? num(usage.cache_read_tokens),
      cacheCreation: num(usage.cacheWriteTokens),
      cacheIncluded: true,
      note: 'totalTokens 已含缓存；缓存明细仅保留，不重复相加',
    });
  }
  st.usageOk = st.tokens.known;
}

// 字段存在且非 null 即视为工具调用（缺失与显式 null 不算）。
function present(src: Json, key: string): boolean {
  return src[key] !== undefined && src[key] !== null;
}

function onAgy(o: Json, st: State, emit: Emit, l: Launch): void {
  const event = str(o.event);
  if (event === 'init') {
    st.inits += 1;
    const topModel = str(o.model);
    const nestedModel = str(obj(o.init).model);
    if (topModel && nestedModel && topModel !== nestedModel) st.modelConflict = true;
    const model = topModel || nestedModel;
    if (st.initModel && model && st.initModel !== model) st.modelConflict = true;
    if (model && !st.initModel) st.initModel = model;
    if (model) st.model = model;
    const topSession = str(o.conversation_id) || str(o.session_id);
    const nestedSession = str(obj(o.init).conversation_id) || str(obj(o.init).session_id);
    if (topSession && nestedSession && topSession !== nestedSession) st.sessionConflict = true;
    const sessionId = topSession || nestedSession;
    if (st.initSessionId && sessionId && st.initSessionId !== sessionId) st.sessionConflict = true;
    if (sessionId && !st.initSessionId) st.initSessionId = sessionId;
    return;
  }
  if (event === 'step_update') {
    st.agyStepSeq += 1;
    const outerStep = obj(o.step_update);
    const hasOuterStep = Object.keys(outerStep).length > 0;
    const innerStep = obj(outerStep.step_update);
    const hasInnerStep = Object.keys(innerStep).length > 0;
    const step = hasInnerStep ? innerStep : outerStep;
    const stepSources: Json[] = hasInnerStep ? [innerStep, outerStep] : hasOuterStep ? [outerStep] : [];
    const sources: Json[] = hasInnerStep ? [innerStep, outerStep, o] : [outerStep, o];
    const stepType =
      sources.map((src) => str(src.step_type).trim().toLowerCase()).find((v) => v !== '') ??
      (str(step.type).trim().toLowerCase() || str(outerStep.type).trim().toLowerCase());
    const stepState = extractAgyStepState(sources);
    const lowState = stepState.lowState;
    const stepKeyInfo = extractAgyStepKey(stepSources, o);
    const knownToolStep = Boolean(stepKeyInfo.key && st.agyToolSteps.has(stepKeyInfo.key));
    const extractedTool = extractAgyStepToolName(sources, stepType);
    const rawToolName =
      sources.map((src) => str(src.tool_name).trim() || str(src.toolName).trim()).find((v) => v !== '') ?? '';
    const tool = rawToolName || extractedTool.name;
    if (isAgyDeniedStatus(lowState)) st.stepDenied += 1;
    // step_type 含 tool，或 tool/tool_call/tool_name/tool_info 非 null，或已知工具步骤更新，或只读工具步型：一律视为工具，必须拦截。
    const isTool =
      knownToolStep ||
      stepType.includes('tool') ||
      sources.some(
        (src) =>
          present(src, 'tool') ||
          present(src, 'tool_call') ||
          present(src, 'tool_name') ||
          present(src, 'toolName') ||
          present(src, 'tool_info') ||
          present(src, 'toolInfo'),
      ) ||
      Boolean(extractedTool.name) ||
      extractedTool.conflict;
    if (isTool) {
      const preExecDeny =
        stepState.phase === 'error' ? extractAgyReadFilePreExecDeny(sources) : { matchedPath: '', conflict: false };
      const targetPathInfo = extractAgyStepTargetPath(sources, l.cwd);
      let stepKey = stepKeyInfo.key;
      if (!stepKey) stepKey = `anon#${++st.agyAnonToolSeq}`;
      let rec = st.agyToolSteps.get(stepKey);
      if (!rec) {
        rec = {
          idKind: stepKeyInfo.kind,
          stepIndex: stepKeyInfo.stepIndex,
          idConflict: stepKeyInfo.conflict,
          toolName: extractedTool.name,
          toolConflict: extractedTool.conflict,
          statusConflict: stepState.conflict,
          targetPath: targetPathInfo.targetPath,
          targetPathConflict: targetPathInfo.conflict,
          executed: false,
          enteredRunning: false,
          denied: false,
          sawActive: false,
          activeHadReadFile: false,
          activeMissingReadFile: false,
          sawError: false,
          errorHadReadFile: false,
          sawSuccess: false,
          sawOtherRunning: false,
          afterTerminalTransition: false,
          preExecReadFileDenyPath: '',
          preExecDenyConflict: false,
          finalStatus: lowState,
          finalPhase: stepState.phase,
          eventCount: 1,
          lastStepSeq: st.agyStepSeq,
        };
        st.agyToolSteps.set(stepKey, rec);
      } else {
        if (rec.sawError || rec.sawSuccess || rec.denied) rec.afterTerminalTransition = true;
        if (stepKeyInfo.conflict) rec.idConflict = true;
        if (stepKeyInfo.stepIndex !== undefined) {
          if (rec.stepIndex !== undefined && rec.stepIndex !== stepKeyInfo.stepIndex) rec.idConflict = true;
          else if (rec.stepIndex === undefined) rec.stepIndex = stepKeyInfo.stepIndex;
        }
        if (extractedTool.conflict) rec.toolConflict = true;
        if (stepState.conflict) rec.statusConflict = true;
        if (targetPathInfo.conflict) rec.targetPathConflict = true;
        if (extractedTool.name) {
          if (rec.toolName && rec.toolName !== extractedTool.name) rec.toolConflict = true;
          else rec.toolName = extractedTool.name;
        }
        if (targetPathInfo.targetPath) {
          if (rec.targetPath && !pathsEquivalent(rec.targetPath, targetPathInfo.targetPath, l.cwd)) {
            rec.targetPathConflict = true;
          } else if (!rec.targetPath) {
            rec.targetPath = targetPathInfo.targetPath;
          }
        }
        rec.finalStatus = lowState;
        rec.finalPhase = stepState.phase;
        rec.eventCount += 1;
        rec.lastStepSeq = st.agyStepSeq;
      }
      if (isAgyDeniedStatus(lowState)) {
        rec.denied = true;
      } else if (AGY_SUCCESS_STATUSES.has(lowState)) {
        rec.executed = true;
        rec.sawSuccess = true;
      } else if (AGY_ERROR_STATUSES.has(lowState)) {
        rec.executed = true;
        rec.sawError = true;
        if (extractedTool.name === 'read_file' && !extractedTool.conflict) rec.errorHadReadFile = true;
        if (preExecDeny.conflict) {
          rec.preExecDenyConflict = true;
        } else if (preExecDeny.matchedPath) {
          if (rec.preExecReadFileDenyPath && rec.preExecReadFileDenyPath !== preExecDeny.matchedPath) {
            rec.preExecDenyConflict = true;
          } else {
            rec.preExecReadFileDenyPath = preExecDeny.matchedPath;
          }
          if (rec.targetPath && !pathsEquivalent(rec.targetPath, preExecDeny.matchedPath, l.cwd)) {
            rec.targetPathConflict = true;
          }
        }
      } else if (AGY_EXECUTED_STATUSES.has(lowState)) {
        rec.executed = true;
        rec.sawOtherRunning = true;
      } else if (AGY_ACTIVE_STATUSES.has(lowState)) {
        rec.enteredRunning = true;
        rec.sawActive = true;
        if (extractedTool.name === 'read_file' && !extractedTool.conflict) rec.activeHadReadFile = true;
        else rec.activeMissingReadFile = true;
      } else if (!AGY_PRE_EXEC_STATUSES.has(lowState)) {
        rec.enteredRunning = true;
        rec.sawOtherRunning = true;
      }
      const displayTool = rec.toolName || extractedTool.name || tool;
      if (!st.toolSeen.has(stepKey)) {
        st.toolSeen.add(stepKey);
        st.tools += 1;
        emit({
          type: 'tool',
          title: `工具 ${displayTool || '未知'}`,
          body:
            toolPath(step, l.cwd) ||
            toolPath(outerStep, l.cwd) ||
            toolPath(o, l.cwd) ||
            toolPath(obj(step.tool_info), l.cwd),
        });
      }
    } else {
      if (isAgyDeniedStatus(lowState)) st.agyUnknownDeniedSteps += 1;
      const strippedStepType = stepType.replace(/^cortex_step_type_/, '');
      if (!strippedStepType || !AGY_PASSIVE_NON_TOOL_STEP_TYPES.has(strippedStepType)) {
        st.agyUnexpectedStep = true;
      }
      if (stepType) {
        if (isAgyErrorStepType(stepType)) {
          const stepMeta = inspectAgyErrorMetadata(hasInnerStep ? [innerStep, outerStep] : [outerStep], true);
          const topMeta = inspectAgyErrorMetadata([o], false);
          if (stepMeta.quota5h || topMeta.quota5h) st.agyStepQuota5h = true;
          if (stepMeta.quotaExhausted || topMeta.quotaExhausted) st.agyStepQuotaExhausted = true;
          if (stepMeta.authError || topMeta.authError) st.agyStepAuthError = true;
          if (stepMeta.rejected || topMeta.rejected) st.agyStepRejected = true;
          if (!st.quotaResetAt) st.quotaResetAt = stepMeta.quotaResetAt || topMeta.quotaResetAt;
          const summary = stepMeta.quota5h
            ? stepMeta.summary
            : topMeta.quota5h
              ? topMeta.summary
              : stepMeta.summary || topMeta.summary;
          if (summary) st.agyErrorText = summary;
        }
        emit({ type: 'step', title: `步骤 ${stepType}`, body: '' });
      }
    }
    return;
  }
  if (event !== 'result') return;
  st.terminals += 1;
  if (st.terminal) {
    // 重复终态：必须判失败，绝不双计 tokens。
    st.dupTerminal = true;
    return;
  }
  const r = obj(o.result);
  st.terminal = 'result';
  st.statusText = str(r.status);
  st.statusOk = st.statusText === 'SUCCESS';
  st.finalText = str(r.response);
  const nestedSession = str(r.conversation_id);
  const topSession = str(o.conversation_id);
  if (nestedSession && topSession && nestedSession !== topSession) st.sessionConflict = true;
  st.sessionId = nestedSession || topSession;
  if (st.initSessionId && st.sessionId && st.initSessionId !== st.sessionId) st.sessionConflict = true;
  const nestedModel = str(r.model);
  const topModel = str(o.model);
  if (nestedModel && topModel && nestedModel !== topModel) st.modelConflict = true;
  const model = nestedModel || topModel;
  st.resultModel = model;
  if (st.initModel && model && st.initModel !== model) st.modelConflict = true;
  if (model) st.model = model;
  if (st.statusText === 'ERROR') {
    const resultMeta = inspectAgyErrorMetadata([r], true);
    const topMeta = inspectAgyErrorMetadata([o], false);
    if (resultMeta.quota5h || topMeta.quota5h || st.agyStepQuota5h) {
      st.quota5hSignal = true;
    }
    if (resultMeta.quotaExhausted || topMeta.quotaExhausted || st.agyStepQuotaExhausted || st.quota5hSignal) {
      st.quotaExhaustedSignal = true;
    }
    if (resultMeta.authError || topMeta.authError || st.agyStepAuthError) {
      st.authErrorSignal = true;
    }
    if (resultMeta.rejected || topMeta.rejected || st.agyStepRejected) {
      st.rejectedSignal = true;
    }
    if (!st.quotaResetAt) {
      st.quotaResetAt = resultMeta.quotaResetAt || topMeta.quotaResetAt;
    }
    const summary = resultMeta.quota5h
      ? resultMeta.summary
      : topMeta.quota5h
        ? topMeta.summary
        : st.agyStepQuota5h && st.agyErrorText
          ? st.agyErrorText
          : resultMeta.summary || topMeta.summary || st.agyErrorText;
    if (summary) st.agyErrorText = summary;
    if (!st.finalText && st.agyErrorText) st.finalText = st.agyErrorText;
  }
  const turns = num(r.num_turns);
  if (turns !== undefined) st.turns = turns;
  const deniedActions = r.denied_actions;
  if (deniedActions === undefined || deniedActions === null) {
    // 真实 agy 无拒绝时允许缺失或 null，等价空数组。
    st.deniedActionsOk = true;
    st.deniedActions = 0;
  } else if (Array.isArray(deniedActions)) {
    st.deniedActionsOk = true;
    st.deniedActions = (deniedActions as unknown[]).length;
    for (const item of deniedActions as unknown[]) {
      const name = extractDeniedActionTool(item);
      if (!name || !READ_ONLY_TOOL_NAMES.has(name)) {
        st.agyDeniedActionsAllReadOnly = false;
      } else {
        st.agyDeniedActionTools.push(name);
      }
    }
  } else {
    st.deniedActionsOk = false; // 格式非法必须拦截
    st.deniedActions = 0;
    st.agyDeniedActionsAllReadOnly = false;
  }
  st.denied = Math.max(st.stepDenied, st.deniedActions); // 保留步骤拒绝记录
  const usage = obj(r.usage);
  const input = num(usage.input_tokens);
  const output = num(usage.output_tokens);
  const cacheRead = num(usage.cache_read_tokens);
  const total = num(usage.total_tokens);
  // 用量完整性：total_tokens 必须恰等于 input_tokens + output_tokens，再另加 cache_read_tokens。
  const usageOk =
    input !== undefined &&
    output !== undefined &&
    cacheRead !== undefined &&
    total !== undefined &&
    total === input + output;
  st.usageOk = usageOk;
  if (usageOk) {
    st.tokens = knownTokens({
      input,
      output,
      cacheRead,
      total: total + cacheRead,
      cacheIncluded: false,
      note: 'total_tokens=input_tokens+output_tokens，另加 cache_read_tokens',
    });
    st.usage = { input_tokens: input, output_tokens: output, cache_read_tokens: cacheRead, total_tokens: total };
  } else {
    st.tokens = unknownTokens('终态缺少或不自洽的 usage 字段');
    st.usage = {};
  }
}

function dispatch(l: Launch, o: Json, st: State, emit: Emit): void {
  if (l.client === 'claude') onClaude(o, st, emit, l);
  else if (l.client === 'mcode') onMcode(o, st, emit, l);
  else onAgy(o, st, emit, l);
}

// Antigravity 严格复核放行：恰好一次 init 与一次 result、init.model 真实且匹配请求、
// 唯一终态、单轮、零工具、零拒绝（含步骤拒绝记录）、denied_actions 合法、用量自洽。
function agyStrictOk(st: State, l: Launch): boolean {
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal) return false;
  if (st.modelConflict || st.sessionConflict) return false;
  if (!st.initModel || st.model !== st.initModel) return false;
  if (l.model && st.initModel !== l.model) return false;
  if (st.terminal !== 'result' || !st.statusOk) return false;
  if (st.sessionId === '') return false;
  if (st.turns !== 1) return false;
  if (st.tools !== 0 || st.denied !== 0 || st.stepDenied !== 0) return false;
  if (!st.deniedActionsOk || !st.usageOk) return false;
  return true;
}

// Claude 原生复核：init 与 result 必须共同证明同一 UUID 会话和同一真实模型。
// usage 缺失只影响计量，不影响回执协议；其它关键证据均不得默认成功。
function claudeStrictOk(st: State, l: Launch): boolean {
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal) return false;
  if (st.terminal !== 'result' || !st.statusOk || !st.isErrorOk || st.syntheticApiError) return false;
  if (!l.model || !st.initModel || !st.resultModel || st.modelConflict || st.initModel !== st.resultModel) return false;
  if (st.initModel !== l.model || st.resultModel !== l.model) return false;
  if (!UUID_RE.test(st.initSessionId) || !UUID_RE.test(st.sessionId)) return false;
  if (st.sessionConflict || st.initSessionId !== st.sessionId) return false;
  if (st.turns !== 1 || st.tools !== 0 || st.denied !== 0 || st.stepDenied !== 0) return false;
  return st.deniedActionsOk;
}

// 自主开发允许编辑工具，但仍须证明真实模型就是本机显式配置模型，且会话证据一致。
function claudeAutonomousEditOk(st: State, l: Launch): boolean {
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return false;
  if (!st.statusOk || !st.isErrorOk || st.syntheticApiError || st.modelConflict || st.sessionConflict) return false;
  if (!l.model || st.initModel !== l.model || st.resultModel !== l.model) return false;
  return UUID_RE.test(st.initSessionId) && UUID_RE.test(st.sessionId) && st.initSessionId === st.sessionId;
}

// 只有 Claude 唯一可信失败终态（已核验会话、模型与终态来源，无冲突/重复/超时）才允许判定为明确 5h 限额。
function claudeTrustedQuota5h(
  st: State,
  l: Launch,
  status: Outcome['status'],
  timedOut: boolean,
  exitCode: number | null,
): boolean {
  if (l.client !== 'claude' || !st.quota5hSignal) return false;
  if (timedOut || exitCode === null || status !== 'failed') return false;
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return false;
  if (!st.isError || st.statusOk) return false;
  if (st.modelConflict || st.sessionConflict) return false;
  if (!st.initModel || (l.model && st.initModel !== l.model)) return false;
  if (st.resultModel && st.resultModel !== st.initModel) return false;
  return UUID_RE.test(st.initSessionId) && UUID_RE.test(st.sessionId) && st.initSessionId === st.sessionId;
}

// 只有 Antigravity 独立复核实际运行 claude-opus-5-5-high 且收到唯一可信 ERROR 失败终态（非零退出、UUID 会话、模型一致、零工具、零拒绝，且明确来自 step_update error_message 或 result 错误元数据中的 5h 第三方限额）才识别。
function agyTrustedQuota5h(
  st: State,
  l: Launch,
  status: Outcome['status'],
  timedOut: boolean,
  exitCode: number | null,
): boolean {
  if (l.client !== 'agy' || l.stage !== 'review' || !st.quota5hSignal) return false;
  if (l.model !== OPUS_REVIEW_MODEL) return false;
  if (timedOut || exitCode === null || exitCode === 0 || status !== 'failed') return false;
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return false;
  if (st.statusText !== 'ERROR' || st.statusOk) return false;
  if (st.modelConflict || st.sessionConflict) return false;
  if (st.tools !== 0 || st.denied !== 0 || st.stepDenied !== 0 || !st.deniedActionsOk) return false;
  if (st.initModel !== OPUS_REVIEW_MODEL || st.model !== OPUS_REVIEW_MODEL) return false;
  if (st.resultModel && st.resultModel !== OPUS_REVIEW_MODEL) return false;
  if (!UUID_RE.test(st.sessionId)) return false;
  if (st.initSessionId && st.initSessionId !== st.sessionId) return false;
  return true;
}

function agyAutonomousEditOk(st: State, l: Launch): boolean {
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return false;
  if (st.modelConflict || st.sessionConflict) return false;
  if (!st.statusOk || !l.model || st.initModel !== l.model || st.model !== l.model) return false;
  return st.sessionId !== '' && st.denied === 0 && st.stepDenied === 0 && st.deniedActionsOk;
}

// 使用真实终态绑定 M4。开始事件可省略模型名，但不能用开始事件替代终态模型。
function mcodeAutonomousOk(st: State, l: Launch): boolean {
  if (l.stage !== 'design' && l.stage !== 'develop') return false;
  if (l.model !== MCODE_M4_CLI_MODEL || !mcodeModelMatches(l.model, st.resultModel)) return false;
  if (st.terminal !== 'exec.completed' || st.inits !== 1 || st.modelConflict || st.sessionConflict) return false;
  if (!st.initSessionId || st.sessionId !== st.initSessionId) return false;
  if (st.initModel && !mcodeModelMatches(l.model, st.initModel)) return false;
  if (l.stage === 'design' && st.tools !== 0) return false;
  return st.finalText.trim() !== '';
}

type AgyToolExecutionAudit = {
  executedTools: number;
  hasSideEffects: boolean;
  deniedTools: string[];
  allDeniedReadOnly: boolean;
};

function findAgySingleReadFilePreExecCandidate(
  st: State,
  l: Launch,
  status: Outcome['status'],
  timedOut: boolean,
  exitCode: number | null,
): AgyToolStep | undefined {
  if (!isAgyAutonomousFirstDesignWithDenyReadFile(l)) return undefined;
  if (timedOut || exitCode !== 0 || status !== 'failed') return undefined;
  if (st.quota5hSignal || st.agyStepQuota5h) return undefined;
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return undefined;
  if (st.statusText !== 'SUCCESS' || st.turns !== 1) return undefined;
  if (!st.usageOk || !st.tokens.known) return undefined;
  if (st.modelConflict || st.sessionConflict) return undefined;
  if (!l.model || st.initModel !== l.model || st.model !== l.model) return undefined;
  if (st.resultModel && st.resultModel !== l.model) return undefined;
  if (!isStrictLowerUuid(st.sessionId)) return undefined;
  if (st.initSessionId && st.initSessionId !== st.sessionId) return undefined;
  if (!st.deniedActionsOk || !st.agyDeniedActionsAllReadOnly) return undefined;
  if (st.agyDeniedActionTools.some((t) => t !== 'read_file')) return undefined;
  if (st.agyUnknownDeniedSteps !== 0 || st.agyUnexpectedStep) return undefined;
  if (st.agyToolSteps.size !== 1 || st.tools !== 1) return undefined;
  const rec = st.agyToolSteps.values().next().value;
  if (!rec) return undefined;
  if (rec.idKind === 'anon' || rec.toolName !== 'read_file') return undefined;
  if (rec.toolConflict || rec.idConflict || rec.statusConflict || rec.targetPathConflict || rec.preExecDenyConflict) {
    return undefined;
  }
  if (rec.sawSuccess || rec.sawOtherRunning || rec.afterTerminalTransition || rec.denied) return undefined;
  if (rec.finalPhase !== 'error' || !rec.sawError || !rec.errorHadReadFile) return undefined;
  if (rec.activeMissingReadFile || (rec.sawActive && !rec.activeHadReadFile)) return undefined;
  return rec;
}

function analyzeAgyToolExecution(st: State, preExecReadFileDenied = false): AgyToolExecutionAudit {
  if (preExecReadFileDenied) {
    return {
      executedTools: 0,
      hasSideEffects: false,
      deniedTools: ['read_file'],
      allDeniedReadOnly: true,
    };
  }
  let executedTools = 0;
  let hasSideEffects = false;
  let allDeniedReadOnly = st.agyDeniedActionsAllReadOnly && st.agyUnknownDeniedSteps === 0;
  const deniedToolSet = new Set<string>();
  for (const t of st.agyDeniedActionTools) deniedToolSet.add(t);
  let pendingUnconfirmedCount = 0;
  let unnamedDeniedStepCount = 0;
  let totalDeniedOrPendingSteps = 0;
  for (const rec of st.agyToolSteps.values()) {
    if (rec.toolConflict || rec.idConflict || rec.statusConflict || rec.targetPathConflict) allDeniedReadOnly = false;
    if (rec.executed) {
      executedTools += 1;
      hasSideEffects = true;
      continue;
    }
    if (rec.denied && isAgyDeniedStatus(rec.finalStatus)) {
      totalDeniedOrPendingSteps += 1;
      if (rec.toolName) {
        if (!READ_ONLY_TOOL_NAMES.has(rec.toolName)) allDeniedReadOnly = false;
        else deniedToolSet.add(rec.toolName);
      } else {
        unnamedDeniedStepCount += 1;
      }
      continue;
    }
    if (!rec.enteredRunning && AGY_PRE_EXEC_STATUSES.has(rec.finalStatus)) {
      totalDeniedOrPendingSteps += 1;
      pendingUnconfirmedCount += 1;
      if (rec.toolName) {
        if (!READ_ONLY_TOOL_NAMES.has(rec.toolName)) allDeniedReadOnly = false;
        else deniedToolSet.add(rec.toolName);
      } else {
        unnamedDeniedStepCount += 1;
      }
      continue;
    }
    executedTools += 1;
    hasSideEffects = true;
  }
  if (pendingUnconfirmedCount > 0) {
    if (
      !st.deniedActionsOk ||
      !st.agyDeniedActionsAllReadOnly ||
      st.agyDeniedActionTools.length < totalDeniedOrPendingSteps
    ) {
      executedTools += pendingUnconfirmedCount;
      hasSideEffects = true;
      allDeniedReadOnly = false;
    }
  }
  if (unnamedDeniedStepCount > 0) {
    if (
      !st.deniedActionsOk ||
      !st.agyDeniedActionsAllReadOnly ||
      st.agyDeniedActionTools.length < totalDeniedOrPendingSteps
    ) {
      allDeniedReadOnly = false;
    }
  }
  const deniedTools = Array.from(deniedToolSet).sort();
  if (deniedTools.length === 0) allDeniedReadOnly = false;
  return { executedTools, hasSideEffects, deniedTools, allDeniedReadOnly };
}

// 仅在自主设计阶段且收到唯一可信终态与结构化只读工具权限拒绝证据（零已执行工具、零副作用、已确认模型与 UUID 会话）时识别。
function agyTrustedDesignReadDenied(
  st: State,
  l: Launch,
  status: Outcome['status'],
  timedOut: boolean,
  exitCode: number | null,
  audit: AgyToolExecutionAudit,
  preExecReadFileDenied = false,
): DenialEvidence | undefined {
  if (l.client !== 'agy' || l.autonomous !== true || l.stage !== 'design' || l.designPlainRetry === true) {
    return undefined;
  }
  if (timedOut || exitCode === null || status !== 'failed') return undefined;
  if (st.quota5hSignal || st.agyStepQuota5h) return undefined;
  if (st.inits !== 1 || st.terminals !== 1 || st.dupTerminal || st.terminal !== 'result') return undefined;
  const terminalStatusAllowed = preExecReadFileDenied
    ? st.statusText === 'SUCCESS' && exitCode === 0 && st.turns === 1 && st.usageOk && st.tokens.known
    : (st.statusText === 'SUCCESS' && exitCode === 0) ||
      st.statusText === 'ERROR' ||
      st.statusText === 'DENIED' ||
      st.statusText === 'PERMISSION_DENIED';
  if (!terminalStatusAllowed) return undefined;
  if (st.modelConflict || st.sessionConflict) return undefined;
  if (!l.model || st.initModel !== l.model || st.model !== l.model) return undefined;
  if (st.resultModel && st.resultModel !== l.model) return undefined;
  if (!UUID_RE.test(st.sessionId)) return undefined;
  if (st.initSessionId && st.initSessionId !== st.sessionId) return undefined;
  if (!st.deniedActionsOk || (!preExecReadFileDenied && st.denied <= 0)) return undefined;
  if (audit.executedTools !== 0 || audit.hasSideEffects || !audit.allDeniedReadOnly || audit.deniedTools.length === 0) {
    return undefined;
  }
  return {
    code: 'READ_ONLY_TOOL_DENIED',
    deniedTools: audit.deniedTools,
    executedTools: 0,
    hasSideEffects: false,
    terminalStatus: st.statusText,
    model: st.model,
    sessionId: st.sessionId,
  };
}

// 客户端协议核实：重复成功终态一律失败；必须拿到真实会话、模型与唯一终态。
function clientProtocolOk(st: State, l: Launch): boolean {
  if (st.dupTerminal) return false;
  if (st.terminals !== 1) return false;
  if (st.sessionId === '' || st.model === '') return false;
  if (l.autonomous === true && l.client === 'mcode') return mcodeAutonomousOk(st, l);
  if (l.autonomous === true && l.stage === 'develop') {
    if (l.client === 'claude') return claudeAutonomousEditOk(st, l);
    if (l.client === 'agy') return agyAutonomousEditOk(st, l);
  }
  if (l.client === 'agy' && (l.stage === 'review' || (l.autonomous === true && l.stage === 'design'))) {
    return agyStrictOk(st, l);
  }
  if (l.client === 'claude' && l.stage === 'review' && l.strictReview === true) {
    return claudeStrictOk(st, l);
  }
  return true;
}

function clientSpawnEnv(l: Launch): Record<string, string | undefined> | undefined {
  if (!l.autonomous && l.stage !== 'review') return undefined;
  const env: Record<string, string | undefined> = {};
  for (const [k, v] of Object.entries(proc.env)) {
    if (v === undefined) continue;
    if (/^(git_|sayhi_external_dir$|sayhi_agent_home$|sayhi_hub_)/i.test(k)) continue;
    env[k] = v;
  }
  return env;
}

function notSent(reason: string): Outcome {
  return {
    status: 'unknown',
    exitCode: null,
    sessionId: '',
    model: '',
    tokens: unknownTokens('未能启动客户端'),
    usage: {},
    terminal: '',
    reason,
    finalText: '',
    tools: 0,
    executedTools: 0,
    hasSideEffects: false,
    denied: 0,
    deniedTools: [],
    turns: 0,
    strict: false,
    quota5h: false,
    quotaExhausted: false,
    quotaResetAt: '',
    authError: false,
    rejected: false,
    notSentConfirmed: true,
    failureCategory: 'NOT_SENT_CONFIRMED',
    readOnlyToolDenied: false,
  };
}

export function runClient(l: Launch, emit: Emit): Promise<Outcome> {
  return new Promise((resolve) => {
    const st = newState();
    let child: Child;
    try {
      // 此时 attempt 已留档。能力缺失时向工作台解释原因，沿用已确认未发送的恢复流程。
      if (l.autonomous && l.client === 'mcode' && l.stage === 'design' && !supportsMcodeDesign(l)) {
        const reason = '无法确认 mcode 支持 lightweight 单步无工具设计。未发送需求，请检查 mcode exec --help。';
        emit({ type: 'meta', title: 'M4 设计已暂停', body: reason });
        resolve(notSent(reason));
        return;
      }
      const spawnEnv = clientSpawnEnv(l);
      child = spawn(l.bin, buildArgv(l), {
        stdio: ['pipe', 'pipe', 'pipe'],
        shell: false,
        cwd: l.cwd,
        ...(spawnEnv ? { env: spawnEnv } : {}),
      });
    } catch {
      resolve(notSent('spawn_failed'));
      return;
    }

    let buffer = '';
    let done = false;
    let timedOut = false;
    let timer: unknown = null;

    const handleLine = (raw: string): void => {
      const line = raw.trim();
      if (!line || line.length > 512 * 1024) return;
      try {
        const parsed: unknown = JSON.parse(line);
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
          dispatch(l, parsed as Json, st, emit);
        }
      } catch {
        // 非 JSON 行忽略
      }
    };

    let flushed = false;
    const flush = (): void => {
      if (flushed) return;
      flushed = true;
      // setEncoding 已保证 UTF-8 字符边界；只补交末尾没有换行的完整 JSONL。
      handleLine(buffer);
      buffer = '';
    };

    const finish = async (code: number | null): Promise<void> => {
      if (done) return;
      done = true;
      if (timer !== null) clearTimer(timer); // 定时器必须清理
      const exitCode = code === null ? null : code;
      const protocolOk = clientProtocolOk(st, l);
      const ok = st.terminal !== '' && st.statusOk && !timedOut && exitCode === 0 && protocolOk;
      const status: Outcome['status'] = st.terminal === '' ? 'unknown' : ok ? 'succeeded' : 'failed';
      let mismatchCode: Outcome['mismatchCode'];
      let reason = '';
      if (timedOut) reason = '超时已终止';
      else if (st.terminal === '') reason = '未收到真实终态事件';
      else if (st.dupTerminal) {
        reason = '收到重复终态事件';
        mismatchCode = 'PROTOCOL_MISMATCH';
      } else if (!st.statusOk) {
        reason = st.isError
          ? `终态失败（is_error=true${st.statusText ? `，subtype=${st.statusText}` : ''}）`
          : st.statusText === 'success'
            ? '终态失败（is_error 非法，subtype=success）'
            : `终态 status=${st.statusText || '未知'}`;
      }
      else if (exitCode !== 0) reason = `退出码 ${String(exitCode)}`;
      else if (!protocolOk) {
        const modelMatchesExpected = (expected: string, actual: string): boolean => {
          if (!expected || !actual) return true;
          return l.client === 'mcode' ? mcodeModelMatches(expected, actual) : actual === expected;
        };
        const modelMismatch =
          st.modelConflict ||
          !modelMatchesExpected(l.model, st.initModel) ||
          !modelMatchesExpected(l.model, st.model);
        const sessionMismatch =
          st.sessionConflict ||
          (Boolean(st.initSessionId) && Boolean(st.sessionId) && st.initSessionId !== st.sessionId);
        if (modelMismatch || sessionMismatch) {
          mismatchCode = 'HANDOFF_MISMATCH';
          reason = `终态绑定错配（${modelMismatch ? '模型冲突或与预期模型不一致' : '会话标识冲突'}）`;
        } else {
          mismatchCode = 'PROTOCOL_MISMATCH';
          reason = '终态未通过协议核实（会话/模型/init/唯一终态/单轮/零工具/零拒绝）';
        }
      }
      // 1) 先保留并执行原有明确拒权规则（denied_actions / 明确 DENIED 步骤状态）。
      let agyAudit = l.client === 'agy' ? analyzeAgyToolExecution(st, false) : undefined;
      let permissionDenial = agyAudit
        ? agyTrustedDesignReadDenied(st, l, status, timedOut, exitCode, agyAudit, false)
        : undefined;
      // 2) 现有严格判断不足时，仅在子进程已确认退出、首个自主 agy 设计且严格前置全部成立时核验执行前 read_file 拒权：
      //    优先核验 stream-json 原生错误字段；若无可靠错误文本，则只读核验本机 0600 原生会话 SQLite 元数据。
      if (!permissionDenial && l.client === 'agy') {
        const candidate = findAgySingleReadFilePreExecCandidate(st, l, status, timedOut, exitCode);
        if (candidate) {
          const projectRoot = l.projectRoot ?? l.cwd;
          let preExecConfirmed = false;
          if (candidate.preExecReadFileDenyPath) {
            preExecConfirmed = verifyAgyReadFileDeniedPath(
              candidate.preExecReadFileDenyPath,
              projectRoot,
              l.projectRootAlias,
              candidate.targetPath || undefined,
            ).confirmed;
          } else if (st.deniedActions === 0 && st.stepDenied === 0 && candidate.stepIndex === 2) {
            try {
              const nativeResult = await verifyAgyNativeDesignReadDenial({
                sessionId: st.sessionId,
                projectRoot,
                projectRootAlias: l.projectRootAlias,
                expectedTargetPath: candidate.targetPath || undefined,
              });
              preExecConfirmed = nativeResult.confirmed;
            } catch {
              preExecConfirmed = false;
            }
          }
          if (preExecConfirmed) {
            agyAudit = analyzeAgyToolExecution(st, true);
            permissionDenial = agyTrustedDesignReadDenied(st, l, status, timedOut, exitCode, agyAudit, true);
          }
        }
      }
      if (permissionDenial) {
        reason = `只读工具权限被拒（${permissionDenial.deniedTools.join(', ')}；零已执行工具、零副作用；终态=${permissionDenial.terminalStatus}）`;
      }
      const trustedQuota5h =
        claudeTrustedQuota5h(st, l, status, timedOut, exitCode) ||
        agyTrustedQuota5h(st, l, status, timedOut, exitCode);
      const trustedTerminalFail =
        !timedOut &&
        exitCode !== null &&
        status === 'failed' &&
        st.terminals === 1 &&
        !st.dupTerminal &&
        !st.modelConflict &&
        !st.sessionConflict;
      const trustedQuotaExhausted = trustedQuota5h || (trustedTerminalFail && st.quotaExhaustedSignal);
      const trustedAuthError = !trustedQuotaExhausted && trustedTerminalFail && st.authErrorSignal;
      const trustedRejected =
        permissionDenial !== undefined ||
        (!trustedQuotaExhausted && !trustedAuthError && trustedTerminalFail && st.rejectedSignal);
      const failureCategory: RecoveryCategory = ok
        ? 'TERMINAL_SUCCESS'
        : st.terminal === '' || timedOut
          ? 'DISPATCHED_NO_TERMINAL'
          : trustedQuotaExhausted
            ? 'QUOTA_EXHAUSTED'
            : trustedAuthError
              ? 'AUTH_ERROR'
              : trustedRejected
                ? 'REJECTED'
                : 'TERMINAL_FAILED';
      resolve({
        status,
        exitCode,
        sessionId: st.sessionId,
        model: st.model,
        observedModel: !st.modelConflict && !st.sessionConflict && st.sessionId
          ? st.resultModel || st.assistantModel || st.initModel : '',
        tokens: st.tokens,
        usage: st.usage,
        terminal: st.terminal,
        reason,
        finalText: st.finalText,
        tools: st.tools,
        executedTools: agyAudit ? agyAudit.executedTools : st.tools,
        hasSideEffects: agyAudit ? agyAudit.hasSideEffects : st.tools > 0,
        denied: permissionDenial ? Math.max(st.denied, 1) : st.denied,
        deniedTools: agyAudit ? agyAudit.deniedTools : [],
        turns: st.turns,
        strict:
          l.client === 'agy' && (l.stage === 'review' || (l.autonomous === true && l.stage === 'design'))
            ? agyStrictOk(st, l)
            : l.client === 'claude' && l.stage === 'review' && l.strictReview === true
              ? claudeStrictOk(st, l)
              : false,
        quota5h: trustedQuota5h,
        quotaExhausted: trustedQuotaExhausted,
        quotaResetAt: trustedQuotaExhausted ? st.quotaResetAt : '',
        authError: trustedAuthError,
        rejected: trustedRejected,
        notSentConfirmed: false,
        failureCategory,
        readOnlyToolDenied: permissionDenial !== undefined,
        ...(permissionDenial ? { permissionDenial } : {}),
        ...(mismatchCode ? { mismatchCode } : {}),
      });
    };

    child.stdout.setEncoding('utf8');
    child.stdout.on('data', (chunk: string) => {
      buffer += chunk;
      let idx = buffer.indexOf('\n');
      while (idx >= 0) {
        const line = buffer.slice(0, idx);
        buffer = buffer.slice(idx + 1);
        idx = buffer.indexOf('\n');
        handleLine(line);
      }
    });

    child.stderr.setEncoding('utf8');
    child.stderr.on('data', () => {
      // 只消费，不保存内容
    });
    child.stdin.on('error', () => {
      // 客户端提前关闭 stdin（EPIPE）时忽略
    });

    child.on('error', () => {
      flush();
      void finish(null);
    });
    child.on('close', (code: number | null) => {
      flush();
      void finish(code);
    });

    if (l.timeoutMs > 0) {
      timer = setTimer(() => {
        if (done) return;
        timedOut = true;
        try {
          child.kill();
        } catch {
          // 忽略
        }
      }, l.timeoutMs);
    }

    try {
      child.stdin.write(buildStdin(l));
      child.stdin.end();
    } catch {
      // 客户端提前关闭 stdin 时忽略
    }
  });
}
