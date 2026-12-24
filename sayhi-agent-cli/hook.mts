#!/usr/bin/env node
// Codex Hook 入口：只读安全元数据（会话、cwd、turn、事件名、工具名、toolUseId）。
// 不联网、不调用模型、不等待 Hub、不输出阻塞决定或附加上下文；任何异常都以非阻塞方式退出 0。
import { crypto, proc } from './node.mts';
import {
  appendEvent,
  bumpDiagnostic,
  knownTokens,
  loadManifest,
  newEvent,
  resolveHookTarget,
  setHomeOverride,
  unknownTokens,
  type EventRecord,
  type HookInput,
  type HookUsage,
  type Tokens,
} from './store.mts';

const MAX_INPUT = 64 * 1024;

// 只收白名单字段：字符串限长，数字只收非负安全整数；token_usage 只取计量四项，不读 error 与任何原文。
function pick(raw: Record<string, unknown>): HookInput {
  const keys = [
    'session_id',
    'cwd',
    'turn_id',
    'hook_event_name',
    'tool_name',
    'tool_use_id',
    'model',
    'request_id',
    'response_id',
    'status',
  ];
  const result: HookInput = {};
  for (const k of keys) {
    const v = raw[k];
    if (typeof v === 'string' && v.length <= 512) (result as unknown as Record<string, string>)[k] = v;
  }
  const attempt = raw.attempt_number;
  if (typeof attempt === 'number' && Number.isSafeInteger(attempt) && attempt >= 0) result.attempt_number = attempt;
  const usage = raw.token_usage;
  if (usage === null) result.token_usage = null;
  else if (usage && typeof usage === 'object' && !Array.isArray(usage)) {
    const u = usage as Record<string, unknown>;
    const safe: HookUsage = {};
    const total = u.total_tokens;
    if (typeof total === 'number' && Number.isSafeInteger(total) && total >= 0) safe.total_tokens = total;
    const input = u.input_tokens;
    if (typeof input === 'number' && Number.isSafeInteger(input) && input >= 0) safe.input_tokens = input;
    const cached = u.cached_input_tokens;
    if (typeof cached === 'number' && Number.isSafeInteger(cached) && cached >= 0) safe.cached_input_tokens = cached;
    const output = u.output_tokens;
    if (typeof output === 'number' && Number.isSafeInteger(output) && output >= 0) safe.output_tokens = output;
    result.token_usage = safe;
  }
  return result;
}

async function readStdin(): Promise<string | undefined> {
  let text = '';
  // 按完整字符串读取：setEncoding 后多字节字符不会在分片边界被拆坏。
  proc.stdin.setEncoding('utf8');
  for await (const chunk of proc.stdin) {
    text += chunk;
    if (text.length > MAX_INPUT) return undefined;
  }
  return text;
}

async function main(): Promise<void> {
  let input: HookInput = {};
  let scopeProject = '';
  try {
    // 数据目录由 CLI 以 --data-dir 显式传入；不依赖继承到的环境变量。
    const i = proc.argv.indexOf('--data-dir');
    const dir = i >= 0 ? proc.argv[i + 1] : undefined;
    if (dir) setHomeOverride(dir);
    // 祖先项目层命令带 --scope-project：只认该项目的显式会话绑定，没有匹配绑定一律忽略。
    const s = proc.argv.indexOf('--scope-project');
    const scope = s >= 0 ? proc.argv[s + 1] : undefined;
    if (scope) scopeProject = scope;
    if (proc.stdin.isTTY) return;
    const raw = await readStdin();
    if (raw === undefined) {
      bumpDiagnostic('hook.input_too_large');
      return;
    }
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      bumpDiagnostic('hook.bad_input');
      return;
    }
    input = pick(parsed as Record<string, unknown>);
  } catch {
    bumpDiagnostic('hook.bad_input');
    return;
  }

  try {
    const target = resolveHookTarget(input, scopeProject);
    if ('ignore' in target) {
      bumpDiagnostic(`hook.ignore.${target.ignore}`);
      return;
    }
    const manifest = loadManifest(target.project.projectId, target.runId);
    if (!manifest) {
      bumpDiagnostic('hook.ignore.run_missing');
      return;
    }

    const event = input.hook_event_name ?? '';
    const session = input.session_id ?? '';
    const turn = input.turn_id ?? '';
    // 所有 Hook 一律归到调度；token 事件绝不改动设计/开发/复核的完成状态。
    const base = {
      projectId: target.project.projectId,
      runId: target.runId,
      attemptId: '',
      agent: 'Codex',
      stage: 'orchestrate',
      body: '', // 不写入原始会话、提示、工具参数、输出与思考内容
      sessionId: '',
      provenance: 'hook' as const,
    };
    let ev: EventRecord;
    if (event === 'PostModelRequest') {
      const requestId = input.request_id ?? '';
      const responseId = input.response_id ?? '';
      const attempt = typeof input.attempt_number === 'number' ? String(input.attempt_number) : '';
      const status = input.status ?? '';
      const statusOk = status === 'completed' || status === 'failed' || status === 'cancelled';
      const usage = input.token_usage && typeof input.token_usage === 'object' ? input.token_usage : undefined;
      const total = usage ? usage.total_tokens : undefined;
      // 稳定标识优先 请求+attempt，其次 会话+turn+response_id；同一 turn 的多个请求不得合并成一条。
      let key = '';
      if (requestId) key = `hook|usage|${session}|${requestId}|${attempt}`;
      else if (responseId) key = `hook|usage|${session}|${turn}|${responseId}|${attempt}`;
      let tokens: Tokens;
      if (key !== '' && statusOk && typeof total === 'number' && Number.isSafeInteger(total) && total >= 0) {
        tokens = knownTokens({
          total,
          input: usage ? usage.input_tokens : undefined,
          output: usage ? usage.output_tokens : undefined,
          cacheRead: usage ? usage.cached_input_tokens : undefined,
          cacheIncluded: true,
          note: 'total_tokens 只计一次；cached_input_tokens 属 input 的一部分，不叠加',
        });
      } else {
        const why = key === '' ? '缺少稳定请求标识' : !statusOk ? `status=${status || '未知'}` : 'token_usage 缺失或非法';
        tokens = unknownTokens(why);
      }
      ev = newEvent({
        ...base,
        type: 'usage',
        title: `模型请求用量（${statusOk ? status : '状态未知'}）`,
        model: input.model ?? '',
        tokens,
        source: 'codex-hook:PostModelRequest',
        nativeId: requestId || responseId,
        dedupKey: key !== '' ? key : `hook|usage|unkeyed|${crypto.randomUUID()}`,
      });
    } else {
      const tool = input.tool_name ?? '';
      let type = 'meta';
      let title = '回合事件';
      if (event === 'UserPromptSubmit') {
        title = '收到用户回合（未记录原文）';
      } else if (event === 'PreToolUse') {
        type = 'tool';
        title = `工具开始：${tool || '未知'}`;
      } else if (event === 'PostToolUse') {
        type = 'tool';
        title = `工具结束：${tool || '未知'}`;
      } else if (event === 'Stop') {
        title = '回合结束';
      } else {
        bumpDiagnostic('hook.unknown_event');
        return;
      }
      ev = newEvent({
        ...base,
        type,
        title,
        model: '',
        tokens: unknownTokens('Hook 不携带用量'),
        source: `codex-hook:${event}`,
        dedupKey: `hook|${session}|${turn}|${event}|${input.tool_use_id ?? ''}`,
      });
    }
    if (!appendEvent(ev)) bumpDiagnostic('hook.duplicate');
  } catch {
    bumpDiagnostic('hook.error');
  }
}

try {
  await main();
} catch {
  try {
    bumpDiagnostic('hook.fatal');
  } catch {
    // 连诊断都写不了时静默退出，保持非阻塞
  }
}
proc.exitCode = 0;
