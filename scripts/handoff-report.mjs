// 本机只读交接报告：node scripts/handoff-report.mjs <runId> [--dialogue]
// 只向 stdout 输出 Markdown。不启动子进程、不联网、不写文件、不读凭据，输入正文一律不读。
import {lstatSync, readFileSync, realpathSync} from "node:fs";
import {join} from "node:path";
import {UUID, bodyOf, dataRoot, digest, sameAttempt, stageOrder, stageTokens, stages as definitions, succeeded, validText} from "./handoff-evidence.mjs";

const REFUSED = Symbol("refused");
const [id, ...args] = process.argv.slice(2);

function fail(text) {
    process.stderr.write("无法生成交接报告：" + text + "\n");
    process.exit(1);
}

if (!UUID.test(id ?? "") || args.some(a => a !== "--dialogue")) {
    fail("用法 node scripts/handoff-report.mjs <runId> [--dialogue]，runId 须为小写 UUID");
}

// 数据根按脚本位置解析，不依赖 cwd；根只解析一次，其下每一层都必须是普通目录或普通文件。
let root;
try {
    root = dataRoot();
} catch {
    fail("数据目录不可用，请确认 SAYHI_DATA_DIR 或仓库内的 .local/self");
}

// 逐层 lstat：任何一层是符号链接、非常规文件或读取受限都拒读，路径不会越出数据根。
function stat(rel) {
    let path = root, st;
    for (const part of rel.split("/")) {
        path = join(path, part);
        try { st = lstatSync(path); } catch (e) {
            if (e.code === "ENOENT") return null;
            throw REFUSED;
        }
        if (st.isSymbolicLink() || realpathSync(path) !== path) throw REFUSED;
    }
    if (!st.isFile() && !st.isDirectory()) throw REFUSED;
    return {dir:st.isDirectory()};
}

// 只报存在性，不读正文。用于 *-input.md、planning、implementation 与无配对回执的手工文件。
function present(rel) {
    try {
        const st = stat(rel);
        if (!st) return "未见";
        return st.dir ? "目录" : "文件";
    } catch {
        return "拒读";
    }
}

function load(rel) {
    try {
        const st = stat(rel);
        if (st === null) return {state:"missing"};
        if (st.dir) return {state:"refused"};
        return {state:"ok", text:readFileSync(join(root, rel), "utf8")};
    } catch (e) { return {state:e === REFUSED ? "refused" : "bad"}; }
}

function loadJson(rel) {
    const file = load(rel);
    if (file.state !== "ok") return file;
    try {
        const value = JSON.parse(file.text);
        return value && typeof value === "object" && !Array.isArray(value) ? {state:"ok", value} : {state:"bad"};
    } catch {
        return {state:"bad"};
    }
}

const obj = v => (v && typeof v === "object" && !Array.isArray(v) ? v : {});
const str = v => (typeof v === "string" ? v : typeof v === "number" || typeof v === "boolean" ? String(v) : null);
function num(value) {
    if (typeof value === "string" && /^\d+$/.test(value)) value = Number(value);
    return Number.isSafeInteger(value) && value >= 0 ? value : null;
}
const bad = file => file.state === "bad" || file.state === "refused";
const label = file => ({ok:"文件", missing:"未见", bad:"损坏", refused:"拒读"})[file.state];
const damaged = () => ({state:"check", notes:["产物损坏或被拒读，不能据此判断是否已调用"]});

// 所有不可信内容都要转义后才进表格；正文一律缩进成代码块，避免注入链接和 HTML。
const clean = text => text.replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g, "");
const cell = v => v == null ? "未知" : clean(String(v)).slice(0, 120)
    .replace(/\s+/g, " ").replace(/[\\|`<>[\]]/g, c => "\\" + c);
const block = text => clean(text).split(/\r\n?|\n/).map(line => line.trim() ? "    " + line : "").join("\n");
const field = name => "`" + name + "`";
const table = (head, rows) => ["| " + head.join(" | ") + " |", "| " + head.map(() => "---").join(" | ") + " |",
    ...rows.map(row => "| " + row.join(" | ") + " |")].join("\n");
const kv = (title, pairs) => "**" + title + "**\n\n" + table(["字段", "值"], pairs.map(([k, v]) => [field(k), cell(v)]));

const base = "handoff/" + id;
const rec = name => loadJson(base + "/records/" + name);
const hist = name => load(base + "/history/" + name);
const input = name => present(base + "/records/" + name);

const run = loadJson("runs/" + id + "/run.json");
if (run.state !== "ok") fail("runs/" + id + "/run.json " + ({missing:"未见", bad:"已损坏", refused:"被拒读"})[run.state]);
const r = run.value;
if (r.runId !== id) fail("run.json 的 runId 与目录名不一致，须人工核对");
if (!Array.isArray(r.steps) || r.steps.some(step => !validText(step?.role))) {
    fail("无法核对 run.json 中的步骤记录");
}
const steps = r.steps;

function stageFiles(name) {
    const {stem, history} = definitions[name];
    return {
        input:input(stem + "-input.md"), start:rec(stem + "-start.json"),
        result:rec(stem + ".json"), hist:hist(history)
    };
}

const lock = rec("handoff-lock.json");
const kun = {...stageFiles("kun"), thread:rec("kun-thread.json"), turn:rec("kun-turn.json"),
    turnStart:rec("02-kun-turn-start.json"), verified:rec("02-kun-verified.json")};
const claude = stageFiles("claude");
let implementer;
try {
    implementer = stageOrder(join(root, base))[2];
} catch {
    fail("请核对实施回执的唯一性");
}
const legacy = implementer === "minimax";
const client = legacy ? "MiniMax Code" : "Claude Code";
const {stem, history} = definitions[implementer];
const implementation = stageFiles(implementer);
const extra = {planning:present(base + "/planning"), work:present(base + "/implementation"),
    first:present(base + "/history/01-三方原始讨论.md"), review:present(base + "/history/03b-Claude-Code源码复核.md")};

const kunRecord = obj(kun.result.value), claudeRecord = obj(claude.result.value), implRecord = obj(implementation.result.value);
const kunBody = bodyOf("kun", kunRecord);
const claudeBody = bodyOf("claude", claudeRecord);
const implBody = bodyOf(implementer, implRecord);
const matched = (file, body) => file.state === "ok" && validText(body) && file.text === body;
const kunMatched = matched(kun.hist, kunBody);
const claudeMatched = matched(claude.hist, claudeBody);
const implMatched = matched(implementation.hist, implBody);

const check = note => ({state:"check", notes:[note]});
function stateOf(name, files, matching) {
    const result = files.result.value;
    const start = files.start.value;
    const isKun = name === "kun";
    const refs = isKun ? [kun.thread, kun.turn, kun.turnStart, kun.verified] : [];
    if ([files.start, files.result, files.hist, ...refs].some(bad) || files.input === "拒读") return damaged();
    const threadId = kun.thread.value?.id;
    const turnId = kun.turn.value?.id;
    const known = validText(threadId) && validText(turnId);
    if (!result) {
        if (start && lock.value?.runId === id && lock.value.pid === start.pid) {
            return {state:"occupied", notes:["发起进程持有执行锁，需查看原进程进度"]};
        }
        if (isKun && known && files.hist.state === "missing" && files.input === "文件" && extra.planning === "目录") {
            return {state:"recheck", notes:["已存线程和轮次，原命令只回查该轮次"]};
        }
        if (start || files.input !== "未见" || files.hist.state === "ok" || refs.some(f => f.value)
                || (isKun && (extra.planning !== "未见" || extra.first !== "未见"))
                || (name === "claude" && extra.review !== "未见")
                || (name === implementer && extra.work !== "未见")) {
            return check("尚无完整结果，须先核对客户端，不能推定未发送");
        }
        return {state:"none", notes:[]};
    }
    if (files.input !== "文件" || extra.planning !== "目录" || extra.first !== "文件") {
        return check("讨论、输入或只读快照不完整");
    }
    if (name === implementer && extra.work !== "目录") return check("未找到实施副本");
    if (isKun && (!known || threadId !== result.id || turnId !== result.turnId)) return check("线程或轮次引用不一致");
    const verified = kun.verified.value;
    const observed = isKun && !start && verified?.runId === id && verified.threadId === threadId
        && verified.turnId === turnId && validText(kunBody) && verified.bodySha === digest(kunBody);
    if (!observed && !start && !result.handoff && !result.execution) {
        const status = {kun:"completed", claude:"success", implement:"success", minimax:"succeeded"}[name];
        if (!matching || result.status !== status) return check("旧回执无法与成功正文配对");
        return {state:"legacy", notes:["正文一致，缺少调用凭据，仅可查阅"]};
    }
    if (!succeeded(name, result)) return check("结果未确认成功，已保留可用回执");
    if (!observed && !sameAttempt(id, name, result, start)) return check("发起凭据和结果不匹配");
    if (isKun && !observed && (!sameAttempt(id, name, result, kun.turnStart.value)
            || kun.turnStart.value.threadId !== threadId)) return check("轮次发起凭据与回执不匹配");
    if (files.hist.state === "missing") return {state:"repair", notes:["可离线核对 --repair-history 条件"]};
    if (!matching) return check("正文与结果不一致，拒绝覆盖");
    return {state:"done", notes:[observed ? "已回查原轮次" : "正文与回执一致"]};
}

const ku = obj(kunRecord.usage), cu = obj(claudeRecord.usage), mu = obj(implRecord.usage);
const claudeTokens = [cu.input_tokens, cu.output_tokens, cu.cache_read_input_tokens, cu.cache_creation_input_tokens].map(num);
const claudeTotal = claudeTokens.includes(null) ? null : num(claudeTokens.reduce((a, b) => a + b, 0));
const usageText = (file, values) => (file.state !== "ok" ? "未知（无可用结果）" : values.every(v => v !== null) ? "各项齐全" : "有缺项，未补零");
const piUsage = steps.map(s => [s.usage?.input, s.usage?.output, s.usage?.cacheRead, s.usage?.cacheWrite].map(num));

const out = [];
out.push("# SayHi AI 交接报告\n\n" + kv("运行概要", [["runId", str(r.runId)], ["status", str(r.status)], ["type", str(r.type)],
    ["codeSha", str(r.codeSha)], ["agentSha", str(r.agentSha)]]));

const stages = [
    ["Kun 设计", stateOf("kun", kun, kunMatched)],
    ["Claude Code 复核", stateOf("claude", claude, claudeMatched)],
    [client + " 实施", stateOf(implementer, implementation, implMatched)]
];
const STATE = {none:"未见记录", occupied:"执行锁占用", recheck:"可人工回查", check:"须人工核对", legacy:"历史记录",
    repair:"正文缺失", done:"记录齐备（非验收）"};
if (lock.state !== "missing") {
    out.push("本轮有执行锁。请先确认原进程是否仍在运行，不能凭经过的时间解锁。"
        + "\n\n" + kv("执行锁", [["lockId", str(lock.value?.lockId)], ["pid", num(lock.value?.pid)],
            ["createdAt", str(lock.value?.createdAt)]]));
}
out.push("## 状态\n\n" + table(["阶段", "状态", "说明"],
    stages.map(([name, s]) => [name, STATE[s.state], s.notes.join("；") || "—"])));

const checks = [];
if (r.status !== "SUCCEEDED" || !["DISCUSS", "COLLAB"].includes(r.type)
        || !["pm", "backend", "qa"].every(role => steps.some(s => s.role === role))) {
    checks.push("Pi 记录未满足三角色交接条件。");
}
if (stages.some(([, s], i) => i > 0 && s.state !== "none" && !["done","legacy"].includes(stages[i-1][1].state))) {
    checks.push("已有后续产物，前一阶段记录不全。请先核对原有客户端。");
}
if (implRecord.usageIncomplete === true) checks.push(client + " 明确标记本次用量不完整。");
if (checks.length) out.push(checks.map(text => "- " + text).join("\n"));

const attempts = [["Kun 线程", kun.start], ["Kun 轮次", kun.turnStart], ["Claude Code", claude.start],
    [client + " 实施", implementation.start]].filter(([, f]) => f.state !== "missing");
if (attempts.length) {
    out.push("## 发起记录\n\n" + table(["阶段", "尝试编号", "进程", "时间"],
        attempts.map(([name, f]) => [name, cell(str(f.value?.attemptId)), cell(num(f.value?.pid)), cell(str(f.value?.createdAt))])));
}
const exits = [["Claude Code", claudeRecord], [client + " 实施", implRecord]].filter(([, r]) => r.execution);
if (exits.length) {
    out.push("## 进程回执\n\n" + table(["客户端", "退出码", "信号", "系统错误", "is_error"],
        exits.map(([name, r]) => [name, cell(num(r.execution.exitCode)), cell(str(r.execution.signal) || "—"),
            cell(str(r.execution.errorCode) || "—"), name === "Claude Code" ? cell(str(r.isError)) : "—"])));
}

out.push("## 结果、正文与用量\n\n" + table(["渠道", "结果已保存", "正文与回执", "用量"], [
    ["Pi 内部讨论", "run.json 可读", "无配对回执，未核对",
        piUsage.length ? (piUsage.every(v => v.every(x => x !== null)) ? "四项齐全" : "有缺项，未补零") : "未知"],
    ["Kun 设计", label(kun.result), kunMatched ? "一致" : "不一致或缺失",
        usageText(kun.result, [num(ku.input_tokens), num(ku.output_tokens), num(ku.cached_tokens), num(ku.cache_write_tokens), num(ku.total_tokens)])],
    ["Claude Code 复核", label(claude.result), claudeMatched ? "一致" : "不一致或缺失",
        usageText(claude.result, claudeTokens)],
    [client + " 实施", label(implementation.result), implMatched ? "一致" : "不一致或缺失",
        usageText(implementation.result, legacy
            ? [num(mu.inputTokens), num(mu.outputTokens), num(mu.cacheReadTokens), num(mu.totalTokens)]
            : [stageTokens(implementer, implRecord)])]]));

out.push("## 产物（相对 handoff/<runId>/，输入与目录只报存在性）\n\n" + table(["路径", "情况"], [
    ["records/02-kun-input.md", kun.input], ["records/03-claude-input.md", claude.input], ["records/" + stem + "-input.md", implementation.input],
    ["records/kun-thread.json", label(kun.thread)], ["records/kun-turn.json", label(kun.turn)],
    ["records/02-kun.json", label(kun.result)], ["records/03-claude.json", label(claude.result)], ["records/" + stem + ".json", label(implementation.result)],
    ["history/01-三方原始讨论.md", extra.first], ["history/02-Kun设计.md", label(kun.hist)], ["history/03-Claude-Code复核.md", label(claude.hist)],
    ["history/03b-Claude-Code源码复核.md", extra.review], ["history/" + history, label(implementation.hist)],
    ["planning", extra.planning], ["implementation", extra.work]].map(([p, v]) => [field(p), v])));

const counters = ["input", "output", "cacheRead", "cacheWrite", "total"];

// 每步都是同一轮内的增量。会话累计值含历史轮次，不能再求和。
function piTotals(items) {
    return counters.map(key => {
        const values = items.map(step => num(step.usage?.[key]));
        if (values.some(value => value === null)) return "未知";
        return cell(num(values.reduce((a, b) => a + b, 0)));
    });
}

if (steps.length) {
    const names = new Set(steps.map(s => str(s.role)));
    const rows = [];
    for (const role of names) {
        const items = steps.filter(s => str(s.role) === role);
        const missing = items.filter(s => !["FINAL", "NOT_SENT"].includes(s.usageState)).length;
        rows.push([cell(role), items.length, ...piTotals(items), missing]);
    }
    out.push("## Pi 各角色用量\n\n" + table(
        ["角色", "步骤", "输入", "输出", "缓存读", "缓存写", "已记录 Token", "未确认步数"], rows));
    out.push("## Pi 逐步记录\n\n" + table(
        ["步骤", "角色", "供应商", "模型", "状态", "计量依据", "输入", "输出", "缓存读", "缓存写", "Token"],
        steps.map(s => [cell(str(s.stepNo)), cell(str(s.role)), cell(str(s.provider)), cell(str(s.model)),
            cell(str(s.status)), cell(str(s.usageState)), ...piTotals([s])])));
} else {
    out.push("## Pi 内部讨论用量\n\n未见步骤记录。");
}

out.push("## Kun 线程累计（输入已含缓存命中）\n\n" + (kun.result.state === "ok" ? kv("records/02-kun.json", [
    ["id", str(kunRecord.id)], ["turnId", str(kunRecord.turnId)], ["status", str(kunRecord.status)], ["model", str(kunRecord.model)],
    ["providerId", str(kunRecord.providerId)], ["usage.input_tokens", num(ku.input_tokens)], ["usage.output_tokens", num(ku.output_tokens)],
    ["usage.cached_tokens", num(ku.cached_tokens)], ["usage.cache_write_tokens", num(ku.cache_write_tokens)],
    ["usage.total_tokens", num(ku.total_tokens)]]) : "未见可用的 Kun 结果记录，用量未知。"));

out.push("## Claude Code 调用用量（仅合计 usage 四项）\n\n" + (claude.result.state === "ok" ? kv("records/03-claude.json", [
    ["sessionId", str(claudeRecord.sessionId)], ["status", str(claudeRecord.status)],
    ["usage.input_tokens", num(cu.input_tokens)], ["usage.output_tokens", num(cu.output_tokens)],
    ["usage.cache_read_input_tokens", num(cu.cache_read_input_tokens)], ["usage.cache_creation_input_tokens", num(cu.cache_creation_input_tokens)],
    ["usage 四项合计", claudeTotal],
    ["modelUsage 的 key（模型名）", Object.keys(obj(claudeRecord.modelUsage)).join("、") || null]])
    : "未见可用的 Claude Code 结果记录，用量未知。"));

const modelRows = Object.entries(obj(claudeRecord.modelUsage));
if (modelRows.length) {
    out.push("**Claude Code 的 modelUsage 明细，已计入上方统计，不再加算**\n\n" + table(
        ["模型", "输入", "输出", "缓存读", "缓存写"], modelRows.map(([name, values]) => [
            cell(name), cell(num(values?.inputTokens)), cell(num(values?.outputTokens)),
            cell(num(values?.cacheReadInputTokens)), cell(num(values?.cacheCreationInputTokens))
        ])));
}

if (!legacy) {
    out.push("## Claude Code 实施用量\n\n" + kv("records/" + stem + ".json", [
        ["sessionId", str(implRecord.sessionId)], ["status", str(implRecord.status)],
        ["模型", Object.keys(obj(implRecord.modelUsage)).join("、") || null],
        ["usage.input_tokens", num(mu.input_tokens)], ["usage.output_tokens", num(mu.output_tokens)],
        ["usage.cache_read_input_tokens", num(mu.cache_read_input_tokens)],
        ["usage.cache_creation_input_tokens", num(mu.cache_creation_input_tokens)],
        ["usage 四项合计", stageTokens(implementer, implRecord)]]));
} else {
    out.push("## MiniMax Code 用量（原样列出，不推算）\n\n" + (implementation.result.state === "ok" ? kv("records/" + stem + ".json", [
    ["sessionId", str(implRecord.sessionId)], ["runId", str(implRecord.runId)], ["status", str(implRecord.status)],
    ["model.modelId", str(obj(implRecord.model).modelId)], ["usage.inputTokens", num(mu.inputTokens)], ["usage.outputTokens", num(mu.outputTokens)],
    ["usage.cacheReadTokens", num(mu.cacheReadTokens)], ["usage.totalTokens", num(mu.totalTokens)],
    ["usageSource", str(implRecord.usageSource)], ["usageIncomplete", str(implRecord.usageIncomplete)],
    ["usageTotalIncludesCacheRead", str(implRecord.usageTotalIncludesCacheRead)]]) : "未见可用的 MiniMax Code 结果记录，用量未知。"));
}

if (args.includes("--dialogue")) {
    const parts = ["## 公开正文（--dialogue）\n\n只含 Pi 的 step.answer 与回执、history 一致的外部输出；不含用户原文、提问、补答、01 讨论与 *-input.md。"];
    for (const s of steps) {
        const answer = str(s.answer);
        if (answer) parts.push("### Pi #" + cell(str(s.stepNo)) + " " + cell(str(s.role)) + "\n\n" + block(answer));
    }
    const bodies = [kunBody, claudeBody, implBody];
    stages.forEach(([name, evidence], i) => {
        const body = ["done","legacy"].includes(evidence.state) ? block(bodies[i]) : "记录尚未核对完整，未展示正文。";
        parts.push("### " + name + "\n\n" + body);
    });
    out.push(parts.join("\n\n"));
}

out.push("## 边界\n\n- 本报告只读数据根内白名单产物，不启动子进程、不联网、不写文件。\n"
    + "- 缺失或旧记录一律标未知，不补零、不推算；已保存输入不等于已发送，记录齐备不等于人工验收。\n"
    + "- 报告不保证重试安全；自动推进由本机配置授权，公开推送仍由人核对后执行。");
console.log(out.join("\n\n"));
