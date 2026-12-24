// 三类客户端协议适配：只抽取公开文本、工具名、终态与用量。
// 固定 argv、禁止 shell、任务简报经 stdin 传入；不落盘原始参数、环境与模型原始流。
import { clearTimer, path, setTimer, spawn, type Child } from './node.mts';
import { digest, knownTokens, scrub, unknownTokens, type Tokens } from './store.mts';

export type ClientName = 'claude' | 'mcode' | 'agy';
export const CLIENT_NAMES: readonly string[] = ['claude', 'mcode', 'agy'];

export type Emit = (e: { type: string; title: string; body: string }) => void;

export type Outcome = {
  status: 'succeeded' | 'failed' | 'unknown';
  exitCode: number | null;
  sessionId: string;
  model: string;
  tokens: Tokens;
  usage: Json;
  terminal: string;
  reason: string;
  finalText: string;
  tools: number;
  denied: number;
  turns: number;
  strict: boolean;
};

export type Launch = {
  client: ClientName;
  bin: string;
  prompt: string;
  stage: string;
  settings: string;
  model: string;
  timeoutMs: number;
  cwd: string;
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

// Antigravity 复核严格配置：toolPermission=strict，禁 shell/网络/读写/mcp；不可被任意 settings 替换。
export const REVIEW_SETTINGS =
  '{"permissions":{"toolPermission":"strict","deny":["command(*)","read_url(*)","execute_url(*)","read_file(*)","write_file(*)","mcp(*)"]},"agentMode":"accept-edits"}';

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

// 只返回参数数组；可执行文件由 runClient 的 spawn(l.bin, ...) 提供，绝不重复塞入。
export function buildArgv(l: Launch): string[] {
  if (l.client === 'claude') {
    // 复核：禁工具、单轮、禁 MCP/斜杠命令、不持久化会话。
    if (l.stage === 'review') {
      return [
        '-p',
        '--restricted',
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
      ];
    }
    return ['-p', '--output-format', 'stream-json', '--verbose'];
  }
  if (l.client === 'mcode') {
    return [
      'exec',
      '--input',
      '-',
      '--output-format',
      'stream-json',
      '--model',
      'minimax/MiniMax-M4',
      '--advisor',
      'off',
      '--permission',
      'smart',
      '--no-ptc',
    ];
  }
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
  // 复核固定使用内置严格配置，忽略任何外部传入的 settings。
  if (l.stage === 'review') args.push('--settings', REVIEW_SETTINGS);
  return args;
}

export function buildStdin(l: Launch): string {
  if (l.client === 'agy') {
    return JSON.stringify({ event: 'user', message: { content: l.prompt } }) + '\n';
  }
  return l.prompt;
}

type State = {
  terminal: string;
  terminals: number;
  inits: number;
  initModel: string;
  dupTerminal: boolean;
  statusOk: boolean;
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
  turns: number;
};

function newState(): State {
  return {
    terminal: '',
    terminals: 0,
    inits: 0,
    initModel: '',
    dupTerminal: false,
    statusOk: false,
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
    const model = str(o.model) || str(obj(o.init).model);
    if (model && !st.model) st.model = model;
    return;
  }
  if (type === 'stream_event') return; // 增量块不展示：不显示思考、不重复拼接
  if (type === 'assistant') {
    const msg = obj(o.message);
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
      } else if (kind === 'tool_use') {
        const key = `tool|${blockId || `${str(msg.id)}|${contentIndex}|${str(item.name)}`}`;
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
  st.statusText = subtype || (o.is_error === true ? 'error' : '');
  st.statusOk = subtype === 'success' && o.is_error !== true;
  st.sessionId = str(o.session_id);
  st.finalText = str(o.result);
  const model = str(o.model);
  if (model) st.model = model;
  else {
    const models = Object.keys(obj(o.modelUsage));
    if (!st.model && models.length > 0) st.model = models[0];
  }
  const usage = obj(o.usage);
  const input = num(usage.input_tokens);
  const output = num(usage.output_tokens);
  const cacheRead = num(usage.cache_read_input_tokens);
  const cacheCreation = num(usage.cache_creation_input_tokens);
  // 非零错误终态同样记录真实用量；字段缺失记未知，绝不补零。
  if (input !== undefined && output !== undefined && cacheRead !== undefined && cacheCreation !== undefined) {
    st.tokens = knownTokens({ input, output, cacheRead, cacheCreation, cacheIncluded: false, note: '四项相加' });
  } else {
    st.tokens = unknownTokens('终态缺少 usage 字段');
  }
}

function onMcode(o: Json, st: State, emit: Emit, l: Launch): void {
  const type = str(o.type);
  if (type === 'exec.started') {
    const model = str(obj(o.model).modelId);
    if (model) st.model = model;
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
  const modelId = str(obj(r.model).modelId);
  if (modelId) st.model = modelId;
  st.sessionId = str(r.sessionId);
  const usage = obj(r.usage);
  const total = num(usage.totalTokens);
  // 只有明确 usageIncomplete=false 且 usageTotalIncludesCacheRead=true 才认总量；否则一律未知。
  const incompleteOk = r.usageIncomplete === false || o.usageIncomplete === false;
  const includesCacheRead = r.usageTotalIncludesCacheRead === true || o.usageTotalIncludesCacheRead === true;
  if (!incompleteOk) st.tokens = unknownTokens('usageIncomplete 未明确为 false');
  else if (!includesCacheRead) st.tokens = unknownTokens('usageTotalIncludesCacheRead 未明确为 true');
  else if (total !== undefined && Number.isSafeInteger(total) && total >= 0) {
    st.tokens = knownTokens({
      total,
      // M4 真实字段：result.usage.inputTokens / outputTokens 已知时必须保留，不得遗漏。
      input: num(usage.inputTokens) ?? num(usage.input_tokens),
      output: num(usage.outputTokens) ?? num(usage.output_tokens),
      cacheRead: num(usage.cacheReadTokens) ?? num(usage.cache_read_tokens),
      // M4 真实字段为 result.usage.cacheWriteTokens；仅保留明细，不重复相加。
      cacheCreation: num(usage.cacheWriteTokens),
      cacheIncluded: true,
      note: 'totalTokens 已含缓存；缓存明细仅保留，不重复相加',
    });
  } else st.tokens = unknownTokens('终态缺少 totalTokens');
}

// 字段存在且非 null 即视为工具调用（缺失与显式 null 不算）。
function present(src: Json, key: string): boolean {
  return src[key] !== undefined && src[key] !== null;
}

function onAgy(o: Json, st: State, emit: Emit, l: Launch): void {
  const event = str(o.event);
  if (event === 'init') {
    st.inits += 1;
    const model = str(o.model) || str(obj(o.init).model);
    if (model && !st.initModel) st.initModel = model;
    if (model) st.model = model;
    return;
  }
  if (event === 'step_update') {
    const step = obj(o.step_update);
    const stepType = (str(step.step_type) || str(o.step_type)).toLowerCase();
    const tool = str(step.tool_name) || str(o.tool_name);
    const state = str(step.status) || str(o.status);
    if (state.toLowerCase() === 'denied') st.stepDenied += 1;
    // step_type 含 tool，或 tool/tool_call/tool_name 非 null：一律视为工具，必须拦截。
    const isTool =
      stepType.includes('tool') ||
      present(step, 'tool') ||
      present(step, 'tool_call') ||
      present(step, 'tool_name') ||
      present(o, 'tool') ||
      present(o, 'tool_call') ||
      present(o, 'tool_name');
    if (isTool) {
      const id = str(step.id) || str(step.step_id) || str(o.step_id) || str(o.id);
      const key = id ? `${id}|${tool}|${stepType}` : '';
      if (!key || !st.toolSeen.has(key)) {
        if (key) st.toolSeen.add(key);
        st.tools += 1;
        emit({ type: 'tool', title: `工具 ${tool || '未知'}`, body: toolPath(step, l.cwd) || toolPath(o, l.cwd) });
      }
    } else if (stepType) emit({ type: 'step', title: `步骤 ${stepType}`, body: '' });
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
  st.sessionId = str(r.conversation_id);
  const model = str(r.model) || str(o.model);
  if (model) st.model = model;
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
  } else {
    st.deniedActionsOk = false; // 格式非法必须拦截
    st.deniedActions = 0;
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
  if (!st.initModel || st.model !== st.initModel) return false;
  if (l.model && st.initModel !== l.model) return false;
  if (st.terminal !== 'result' || !st.statusOk) return false;
  if (st.sessionId === '') return false;
  if (st.turns !== 1) return false;
  if (st.tools !== 0 || st.denied !== 0 || st.stepDenied !== 0) return false;
  if (!st.deniedActionsOk || !st.usageOk) return false;
  return true;
}

// 客户端协议核实：重复成功终态一律失败；必须拿到真实会话、模型与唯一终态。
function clientProtocolOk(st: State, l: Launch): boolean {
  if (st.dupTerminal) return false;
  if (st.terminals !== 1) return false;
  if (st.sessionId === '' || st.model === '') return false;
  const strictReview = l.client === 'agy' && l.stage === 'review';
  if (strictReview) return agyStrictOk(st, l);
  return true;
}

export function runClient(l: Launch, emit: Emit): Promise<Outcome> {
  return new Promise((resolve) => {
    const st = newState();
    let child: Child;
    try {
      child = spawn(l.bin, buildArgv(l), { stdio: ['pipe', 'pipe', 'pipe'], shell: false, cwd: l.cwd });
    } catch {
      resolve({
        status: 'unknown',
        exitCode: null,
        sessionId: '',
        model: '',
        tokens: unknownTokens('未能启动客户端'),
        usage: {},
        terminal: '',
        reason: 'spawn_failed',
        finalText: '',
        tools: 0,
        denied: 0,
        turns: 0,
        strict: false,
      });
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
        if (parsed && typeof parsed === 'object') dispatch(l, parsed as Json, st, emit);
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

    const finish = (code: number | null): void => {
      if (done) return;
      done = true;
      if (timer !== null) clearTimer(timer); // 定时器必须清理
      const exitCode = code === null ? null : code;
      const protocolOk = clientProtocolOk(st, l);
      const ok = st.terminal !== '' && st.statusOk && !timedOut && exitCode === 0 && protocolOk;
      const status: Outcome['status'] = st.terminal === '' ? 'unknown' : ok ? 'succeeded' : 'failed';
      let reason = '';
      if (timedOut) reason = '超时已终止';
      else if (st.terminal === '') reason = '未收到真实终态事件';
      else if (st.dupTerminal) reason = '收到重复终态事件';
      else if (!st.statusOk) reason = `终态 status=${st.statusText || '未知'}`;
      else if (exitCode !== 0) reason = `退出码 ${String(exitCode)}`;
      else if (!protocolOk) reason = '终态未通过协议核实（会话/模型/唯一终态/init/单轮/零工具/零拒绝/用量自洽）';
      resolve({
        status,
        exitCode,
        sessionId: st.sessionId,
        model: st.model,
        tokens: st.tokens,
        usage: st.usage,
        terminal: st.terminal,
        reason,
        finalText: st.finalText,
        tools: st.tools,
        denied: st.denied,
        turns: st.turns,
        strict: l.client === 'agy' && l.stage === 'review' ? agyStrictOk(st, l) : false,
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
      finish(null);
    });
    child.on('close', (code: number | null) => {
      flush();
      finish(code);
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
