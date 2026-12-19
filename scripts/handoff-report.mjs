// 本机只读交接报告：node scripts/handoff-report.mjs <runId> [--dialogue]
// 只向 stdout 输出 Markdown。不启动子进程、不联网、不写文件、不读凭据，输入正文一律不读。
import {lstatSync, readFileSync, realpathSync} from "node:fs";
import {dirname, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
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
const dataDir = process.env.SAYHI_DATA_DIR || join(dirname(fileURLToPath(import.meta.url)), "..", ".local/self");
let root;
try {
    if (lstatSync(resolve(dataDir)).isSymbolicLink()) fail("拒绝使用指向其他位置的数据目录");
    root = realpathSync(resolve(dataDir));
} catch {
    fail("数据目录不可用，请确认 SAYHI_DATA_DIR 或脚本上级的 .local/self");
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
const validText = v => typeof v === "string" && v.trim().length > 0;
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

const kun = {input:input("02-kun-input.md"), thread:rec("kun-thread.json"), turn:rec("kun-turn.json"),
    result:rec("02-kun.json"), hist:hist("02-Kun设计.md")};
const claude = {input:input("03-claude-input.md"), result:rec("03-claude.json"), hist:hist("03-Claude-Code复核.md")};
const minimax = {input:input("04-minimax-input.md"), result:rec("04-minimax.json"), hist:hist("04-MiniMax-Code实施.md")};
const extra = {planning:present(base + "/planning"), work:present(base + "/implementation"),
    first:present(base + "/history/01-三方原始讨论.md"), review:present(base + "/history/03b-Claude-Code源码复核.md")};

const kunRecord = obj(kun.result.value), claudeRecord = obj(claude.result.value), minimaxRecord = obj(minimax.result.value);
const kunBody = Array.isArray(kunRecord.replies) && kunRecord.replies.every(s => typeof s === "string")
    ? kunRecord.replies.join("\n\n") : "";
const claudeBody = claudeRecord.result;
const minimaxBody = minimaxRecord.output;
const matched = (file, body) => file.state === "ok" && validText(body) && file.text === body;
const kunMatched = matched(kun.hist, kunBody);
const claudeMatched = matched(claude.hist, claudeBody);
const minimaxMatched = matched(minimax.hist, minimaxBody);

function kunState() {
    if ([kun.thread, kun.turn, kun.result, kun.hist].some(bad) || kun.input === "拒读") return damaged();
    const threadId = kun.thread.value?.id;
    const turnId = kun.turn.value?.id;
    const known = validText(threadId) && validText(turnId);
    if (kun.result.state === "ok") {
        const notes = [];
        if (!known || threadId !== kunRecord.id || turnId !== kunRecord.turnId) notes.push("线程或轮次引用缺失或与回执不一致");
        if (kunRecord.status !== "completed" || !kunMatched) notes.push("未完成或结果与设计正文无法核对");
        if (kun.input !== "文件" || extra.planning !== "目录" || extra.first !== "文件") notes.push("讨论、输入或只读快照不完整");
        return {state:notes.length ? "check" : "done", notes};
    }
    if (known && kun.hist.state === "missing" && kun.input === "文件" && extra.planning === "目录") {
        return {state:"recheck", notes:["请在 Kun 核对原线程和轮次，勿重新创建"]};
    }
    if (kun.input !== "未见" || kun.thread.value || kun.turn.value || kun.hist.state === "ok"
            || extra.planning !== "未见" || extra.first !== "未见") {
        return {state:"check", notes:["仅有部分设计资料，无法确认调用结果"]};
    }
    return {state:"none", notes:[]};
}

function cliState(stage, success, matching, copyRequired) {
    if (bad(stage.result) || bad(stage.hist) || stage.input === "拒读") return damaged();
    if (stage.result.state === "ok") {
        const notes = [];
        if (stage.input !== "文件") notes.push("缺少输入记录");
        if (!success) notes.push("回执未确认成功");
        if (!matching) notes.push("回执与交接正文无法核对");
        if (copyRequired && extra.work !== "目录") notes.push("未找到实施副本");
        return {state:notes.length ? "check" : "done", notes};
    }
    if (stage.input !== "未见" || stage.hist.state === "ok" || (copyRequired && extra.work !== "未见")) {
        return {state:"check", notes:["仅有部分文件，重新调用可能重复收费"]};
    }
    return {state:"none", notes:[]};
}

const ku = obj(kunRecord.usage), cu = obj(claudeRecord.usage), mu = obj(minimaxRecord.usage);
const claudeTokens = [cu.input_tokens, cu.output_tokens, cu.cache_read_input_tokens, cu.cache_creation_input_tokens].map(num);
const claudeTotal = claudeTokens.includes(null) ? null : num(claudeTokens.reduce((a, b) => a + b, 0));
const usageText = (file, values) => (file.state !== "ok" ? "未知（无可用结果）" : values.every(v => v !== null) ? "各项齐全" : "有缺项，未补零");
const piUsage = steps.map(s => [s.usage?.input, s.usage?.output, s.usage?.cacheRead, s.usage?.cacheWrite].map(num));

const out = [];
out.push("# SayHi AI 交接报告\n\n" + kv("运行概要", [["runId", str(r.runId)], ["status", str(r.status)], ["type", str(r.type)],
    ["codeSha", str(r.codeSha)], ["agentSha", str(r.agentSha)]]));

const stages = [
    ["Kun 设计", kunState()],
    ["Claude Code 复核", cliState(claude, claudeRecord.status === "success", claudeMatched, false)],
    ["MiniMax Code 实施", cliState(minimax, minimaxRecord.status === "succeeded", minimaxMatched, true)]
];
const STATE = {none:"未见记录", recheck:"可人工回查", check:"须人工核对", done:"记录齐备（非验收）"};
out.push("## 状态\n\n" + table(["阶段", "状态", "说明"],
    stages.map(([name, s]) => [name, STATE[s.state], s.notes.join("；") || "—"])));

const checks = [];
if (r.status !== "SUCCEEDED" || !["DISCUSS", "COLLAB"].includes(r.type)
        || !["pm", "backend", "qa"].every(role => steps.some(s => s.role === role))) {
    checks.push("Pi 记录未满足三角色交接条件。");
}
if (stages.some(([, s], i) => i > 0 && s.state !== "none" && stages[i-1][1].state !== "done")) {
    checks.push("已有后续产物，前一阶段记录不全。请先核对原有客户端。");
}
if (minimaxRecord.usageIncomplete === true) checks.push("MiniMax Code 明确标记本次用量不完整。");
if (checks.length) out.push(checks.map(text => "- " + text).join("\n"));

out.push("## 结果、正文与用量\n\n" + table(["渠道", "结果已保存", "正文与回执", "用量"], [
    ["Pi 内部讨论", "run.json 可读", "无配对回执，未核对",
        piUsage.length ? (piUsage.every(v => v.every(x => x !== null)) ? "四项齐全" : "有缺项，未补零") : "未知"],
    ["Kun 设计", label(kun.result), kunMatched ? "一致" : "不一致或缺失",
        usageText(kun.result, [num(ku.input_tokens), num(ku.output_tokens), num(ku.cached_tokens), num(ku.cache_write_tokens), num(ku.total_tokens)])],
    ["Claude Code 复核", label(claude.result), claudeMatched ? "一致" : "不一致或缺失",
        usageText(claude.result, claudeTokens)],
    ["MiniMax Code 实施", label(minimax.result), minimaxMatched ? "一致" : "不一致或缺失",
        usageText(minimax.result, [num(mu.inputTokens), num(mu.outputTokens), num(mu.cacheReadTokens), num(mu.totalTokens)])]]));

out.push("## 产物（相对 handoff/<runId>/，输入与目录只报存在性）\n\n" + table(["路径", "情况"], [
    ["records/02-kun-input.md", kun.input], ["records/03-claude-input.md", claude.input], ["records/04-minimax-input.md", minimax.input],
    ["records/kun-thread.json", label(kun.thread)], ["records/kun-turn.json", label(kun.turn)],
    ["records/02-kun.json", label(kun.result)], ["records/03-claude.json", label(claude.result)], ["records/04-minimax.json", label(minimax.result)],
    ["history/01-三方原始讨论.md", extra.first], ["history/02-Kun设计.md", label(kun.hist)], ["history/03-Claude-Code复核.md", label(claude.hist)],
    ["history/03b-Claude-Code源码复核.md", extra.review], ["history/04-MiniMax-Code实施.md", label(minimax.hist)],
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
    + "\n\n未保存 is_error 与 CLI 退出码，调用是否完整不能由报告证明。" : "未见可用的 Claude Code 结果记录，用量未知。"));

const modelRows = Object.entries(obj(claudeRecord.modelUsage));
if (modelRows.length) {
    out.push("**Claude Code 的 modelUsage 明细，已计入上方统计，不再加算**\n\n" + table(
        ["模型", "输入", "输出", "缓存读", "缓存写"], modelRows.map(([name, values]) => [
            cell(name), cell(num(values?.inputTokens)), cell(num(values?.outputTokens)),
            cell(num(values?.cacheReadInputTokens)), cell(num(values?.cacheCreationInputTokens))
        ])));
}

out.push("## MiniMax Code 用量（原样列出，不推算）\n\n" + (minimax.result.state === "ok" ? kv("records/04-minimax.json", [
    ["sessionId", str(minimaxRecord.sessionId)], ["runId", str(minimaxRecord.runId)], ["status", str(minimaxRecord.status)],
    ["model.modelId", str(obj(minimaxRecord.model).modelId)], ["usage.inputTokens", num(mu.inputTokens)], ["usage.outputTokens", num(mu.outputTokens)],
    ["usage.cacheReadTokens", num(mu.cacheReadTokens)], ["usage.totalTokens", num(mu.totalTokens)],
    ["usageSource", str(minimaxRecord.usageSource)], ["usageIncomplete", str(minimaxRecord.usageIncomplete)],
    ["usageTotalIncludesCacheRead", str(minimaxRecord.usageTotalIncludesCacheRead)]]) : "未见可用的 MiniMax Code 结果记录，用量未知。"));

if (args.includes("--dialogue")) {
    const parts = ["## 公开正文（--dialogue）\n\n只含 Pi 的 step.answer 与回执、history 一致的外部输出；不含用户原文、提问、补答、01 讨论与 *-input.md。"];
    for (const s of steps) {
        const answer = str(s.answer);
        if (answer) parts.push("### Pi #" + cell(str(s.stepNo)) + " " + cell(str(s.role)) + "\n\n" + block(answer));
    }
    const bodies = [kunBody, claudeBody, minimaxBody];
    stages.forEach(([name, evidence], i) => {
        const body = evidence.state === "done" ? block(bodies[i]) : "记录尚未核对完整，未展示正文。";
        parts.push("### " + name + "\n\n" + body);
    });
    out.push(parts.join("\n\n"));
}

out.push("## 边界\n\n- 本报告只读数据根内白名单产物，不启动子进程、不联网、不写文件。\n"
    + "- 缺失或旧记录一律标未知，不补零、不推算；已保存输入不等于已发送，记录齐备不等于人工验收。\n"
    + "- 报告不保证重试安全；外部调用仍由人在本机显式发起，公开推送仍由人核对后执行。");
console.log(out.join("\n\n"));
