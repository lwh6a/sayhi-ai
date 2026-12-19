// 只读本机记录。用固定字段和发言步号索引对话，不把需求、自由文本和构建日志带入摘要。
// 证据核对集中在 collectEvidence，Markdown 报告与工作台 JSON 共用同一份判定，避免重复核对。
import {lstatSync, readFileSync, readdirSync, realpathSync} from "node:fs";
import {basename, join} from "node:path";
import {UUID, bodyOf, matchesBinding, sameAttempt, stageOrder, stageTokens, succeeded} from "./handoff-evidence.mjs";
import {filesOf} from "./handoff-chain.mjs";
import {hash} from "./handoff-release.mjs";
import {checkedPr, prBinding} from "./handoff-pr.mjs";

const TITLE = {kun:"Kun 设计", claude:"Claude Code 设计复核", implement:"Claude Code 实施", minimax:"MiniMax Code 实施"};
const ROLES = {pm:"产品", backend:"后端", qa:"QA"};
// 内部状态用稳定英文标识；报告渲染时映射回原有中文文案，保持输出不变。
const LABEL = {missing:"未记录", pending:"结果未确认", conflict:"证据不一致", recorded:"已记录未成功", confirmed:"已确认"};
const HISTORY = {missing:"未记录", pending:"结果未确认", conflict:"证据不一致", confirmed:"历史确认"};
const table = (head, rows) => ["| " + head.join(" | ") + " |", "| " + head.map(() => "---").join(" | ") + " |",
    ...rows.map(row => "| " + row.join(" | ") + " |")].join("\n");
const num = v => Number.isSafeInteger(v) && v >= 0 ? v : null;
const sha = v => typeof v === "string" && /^[a-f0-9]{40}(?:[a-f0-9]{24})?$/.test(v);
const safeName = v => typeof v === "string" && /^[\w][\w.-]{0,79}$/.test(v)
    && !/(sk-|ghp_|github_pat_|xox|AKIA|eyJ|bearer|secret|password)/i.test(v);
const models = list => [...new Set(list.filter(safeName))].join("、") || "未记录";
const bad = Symbol("不可读");

// 缺失和损坏分开处理。拒绝包含链接的路径，解析错误不回显内容。
function load(path, text = false) {
    try {
        const st = lstatSync(path, {throwIfNoEntry:false});
        if (!st) return null;
        if (!st.isFile() || realpathSync(path) !== path) return bad;
        const content = readFileSync(path, "utf8");
        if (text) return content;
        const value = JSON.parse(content);
        return value && typeof value === "object" && !Array.isArray(value) ? value : bad;
    } catch {
        return bad;
    }
}

function sum(items, key) {
    if (!items.length) return "未知";
    const values = items.map(item => num(item.usage?.[key]));
    const total = values.includes(null) ? null : values.reduce((a, b) => a + b, 0);
    return Number.isSafeInteger(total) ? total : "未知";
}

function piSection(run) {
    if (!run) return "尚无可关联的本机任务记录。";
    const steps = run.steps;
    if (!Array.isArray(steps) || steps.some(s => !Object.hasOwn(ROLES, s?.role) || !num(s.stepNo))) return LABEL.conflict;
    const rows = Object.entries(ROLES).map(([role, title]) => {
        const items = steps.filter(s => s.role === role);
        const final = items.filter(s => s.usageState === "FINAL");
        const notSent = items.filter(s => s.usageState === "NOT_SENT").length;
        return [title, items.map(s => "#" + s.stepNo).join("、") || "—", models(items.map(s => s.model)),
            final.length, items.length - final.length - notSent, notSent,
            ...["input", "output", "cacheRead", "cacheWrite", "total"].map(key => sum(final, key))];
    });
    const total = sum(steps.filter(s => s.usageState === "FINAL"), "total");
    return table(["角色", "步骤", "模型", "已结算", "待核对", "未发送", "输入", "输出", "缓存读", "缓存写", "已确认 Token"], rows)
        + "\n\nPi 已确认小计 " + total + "。按 FINAL 步骤的增量统计，暂计和未知用量不计入，未发送只计步数。";
}

// 阶段证据：状态用英文标识，正文仅在成功且与交接历史一致时保留，供工作台公开投影复用。
function stageEvidence(out, name, counts) {
    const entry = {name, state:"missing", model:null, tokens:null, body:null};
    if (!out) return entry;
    const files = filesOf(out, name);
    const start = load(files.start), result = load(files.result), history = load(files.history, true);
    if ([start, result, history].includes(bad)) {
        entry.state = "conflict";
        return entry;
    }
    if (!result) {
        entry.state = start || history !== null ? "pending" : "missing";
        return entry;
    }
    if (!sameAttempt(basename(out), name, result, start)) {
        entry.state = "conflict";
        return entry;
    }
    if (name === "kun") {
        const thread = load(join(out, "records", "kun-thread.json"));
        const turn = load(join(out, "records", "kun-turn.json"));
        if (thread?.id !== result.id || turn?.id !== result.turnId) {
            entry.state = "conflict";
            return entry;
        }
    }
    const tokens = stageTokens(name, result);
    if (tokens !== null) counts.push(tokens);
    entry.tokens = tokens;
    entry.model = models([result.model?.modelId, result.model, ...Object.keys(result.modelUsage || {})]);
    entry.state = "recorded";
    if (succeeded(name, result)) {
        const body = bodyOf(name, result);
        entry.state = history === null ? "pending" : history === body ? "confirmed" : "conflict";
        if (entry.state === "confirmed") entry.body = body;
    }
    return entry;
}

// 每份候选按自己的摘要关联，旧补丁的复核不能当作最终版本的复核。
function reviewRow(jobDir, gitDir, job, id, key, counts) {
    const record = load(join(jobDir, "review-" + key + ".json"));
    const review = gitDir && load(join(gitDir, "review-" + key + ".json"));
    const bound = review && review !== bad && hash(review) === key && review.runId === id && review.base === job.base
        && review.target === job.target && record?.jobSha === hash(job) && record.runId === id
        && record.reviewId === key && record.patchSha === review.patchSha;
    const prefix = join(jobDir, "critique-" + key);
    const start = load(prefix + ".start.json"), result = load(prefix + ".json"), history = load(prefix + ".md", true);
    const entry = {key, review:bound ? review : null, state:"missing", tokens:null, model:"—", body:null};
    if (!bound || [start, result, history].includes(bad)) {
        entry.state = "conflict";
    } else if (!result) {
        if (start || history !== null) entry.state = "pending";
    } else if (start?.reviewId !== key || result.reviewId !== key || start.patchSha !== review.patchSha
            || result.patchSha !== review.patchSha) {
        entry.state = "conflict";
    } else {
        entry.tokens = stageTokens("claude", result);
        if (entry.tokens !== null) counts.push(entry.tokens);
        entry.model = models(Object.keys(result.modelUsage || {}));
        if (!succeeded("claude", result)) entry.state = "recorded";
        else {
            entry.state = history === null ? "pending" : history === result.result ? "confirmed" : "conflict";
            if (entry.state === "confirmed") entry.body = result.result;
        }
    }
    return entry;
}

// 发布证据：构建、推送、PR 只在整条本机回执链核对通过后才结构化输出，未确认一律为 null。
function releaseEvidence(jobDir, gitDir, job, id, reviews, names) {
    const build = load(join(jobDir, "build.json"));
    const candidate = reviews.find(item => item.key === build?.reviewId);
    const review = candidate?.review;
    const compiled = review && load(join(jobDir, "compiled-" + candidate.key + ".json"));
    const approved = gitDir && load(join(gitDir, "approved.json"));
    const check = typeof build?.attempt === "string" && /^maven-[a-f0-9-]{36}$/.test(build.attempt)
        && load(join(jobDir, build.attempt + ".json"));
    const required = review && (job.plan.requireCodeReview || review.paths.some(p => p.startsWith("scripts/")));
    const reviewed = !required || (candidate.state === "confirmed" && candidate.tokens !== null);
    const tied = review && reviewed && build.id === id && build.base === job.base && build.target === job.target
        && build.tree === review.tree && sha(build.commit) && approved?.commit === build.commit
        && approved.tree === build.tree && approved.runId === id && approved.reviewId === build.reviewId
        && compiled?.attempt === build.attempt && compiled.reviewId === build.reviewId && compiled.checkSha === build.checkSha
        && check?.success === true && check.exitCode === 0 && check.reviewId === build.reviewId
        && check.tree === build.tree && hash(check) === build.checkSha;
    const attempted = names.some(name => /^maven-[a-f0-9-]{36}\.json$/.test(name));
    const buildState = build ? (tied ? "confirmed" : "conflict") : attempted ? "pending" : "missing";
    const skipped = tied && Array.isArray(check.args) && check.args.includes("-DskipTests");
    const intent = load(join(jobDir, "push-intent.json")), pushed = load(join(jobDir, "pushed.json"));
    const pr = load(join(jobDir, "pr.json")), prIntent = load(join(jobDir, "pr-intent.json"));
    const published = tied && pushed && intent && pushed !== bad && intent !== bad && hash(intent) === hash(pushed)
        && pushed.buildId === hash(build) && pushed.commit === build.commit && pushed.base === build.target
        && pushed.head === "sayhi/dev-" + build.commit.slice(0, 16);
    const binding = published && prBinding(id, {build, intent, pushed, pr});
    const receipt = load(join(jobDir, "pr-sync.json"));
    const lastStatus = checkedPr(binding, receipt);
    const status = (ok, file, start) => ok ? "confirmed" : (file || start === bad) ? "conflict" : start ? "pending" : "missing";
    return {
        buildState, skipped,
        reviewId:tied ? build.reviewId : null, commit:tied ? build.commit : null,
        pushState:status(published, pushed, intent), head:published ? pushed.head : null,
        prState:status(binding, pr, prIntent), binding:binding || null, lastStatus, receipt,
        build:tied ? {buildId:hash(build), commit:build.commit, reviewId:build.reviewId, skipped} : null,
        pushed:published ? {publishId:hash(pushed), head:pushed.head} : null,
        pr:binding ? {number:binding.number, url:"https://github.com/" + binding.repository + "/pull/" + binding.number,
            status:lastStatus ? receipt.status : null, checkedAt:lastStatus ? receipt.checkedAt : null,
            mergeCommit:lastStatus ? receipt.mergeCommit : null} : null
    };
}

function releaseSection(r) {
    return table(["项目", "本机记录"], [
        ["编译与批准", LABEL[r.buildState]], ["构建", r.skipped ? "编译通过，按记录跳过测试" : "—"],
        ["审查摘要", r.reviewId ?? "—"], ["候选提交", r.commit ?? "—"],
        ["推送", HISTORY[r.pushState]], ["远端候选分支", r.head ?? "—"],
        ["PR", HISTORY[r.prState]], ["PR 编号", r.binding ? "#" + r.binding.number : "—"],
        ["上次核对时间（UTC）", r.lastStatus ? r.receipt.checkedAt : "—"],
        ["核对时的 PR 状态", r.lastStatus || (r.receipt === null ? "尚未核对" : LABEL.conflict)],
        ["合入提交", r.lastStatus && r.receipt.mergeCommit ? r.receipt.mergeCommit : "—"]
    ]) + "\n\n本报告只读本机回执，不重新解析 Git 对象或构建日志。PR 状态以核对时间为准，执行 sync-pr 可主动更新。";
}

// 报告与工作台共用的证据核对。校验失败即抛出，不返回半成品；不含原始需求、输入或凭据。
export function collectEvidence(requestId, jobDir, dataDir) {
    const job = load(join(jobDir, "job.json"));
    if (job?.plan?.requestId !== requestId || !sha(job.base)) throw new Error();
    const accepted = load(join(jobDir, "accepted.json"));
    if (accepted && (typeof accepted.runId !== "string" || !UUID.test(accepted.runId) || accepted.jobSha !== hash(job))) {
        throw new Error();
    }
    const id = accepted?.runId;
    const run = id && load(join(dataDir, "runs", id, "run.json"));
    if (!matchesBinding(job, run)) throw new Error();
    if (run && (run.runId !== id || run.threadId !== accepted.threadId || run.requestId !== requestId
            || run.message !== job.plan.message || run.type !== "COLLAB"
            || run.projectId + "~" + run.environment !== job.connection?.projectKey)) throw new Error();
    const out = id && join(dataDir, "handoff", id);
    const gitDir = id && join(dataDir, "git", id);
    const counts = [];
    const stageList = stageOrder(out).map(name => stageEvidence(out, name, counts));
    const names = readdirSync(jobDir).sort();
    const keys = new Set();
    for (const name of names) {
        const match = name.match(/^(?:review|critique)-([a-f0-9]{64})(?:\.start)?\.(?:json|md)$/);
        if (match) keys.add(match[1]);
    }
    const reviews = [...keys].sort().map(key => reviewRow(jobDir, gitDir, job, id, key, counts));
    const external = counts.length ? counts.reduce((a, b) => a + b, 0) : "未知";
    const stopped = names.includes("stop.json");
    return {requestId, job, jobSha:hash(job), base:job.base, id, run, stages:stageList, reviews, external, stopped,
        release:releaseEvidence(jobDir, gitDir, job, id, reviews, names)};
}

function compose(requestId, jobDir, dataDir) {
    const ev = collectEvidence(requestId, jobDir, dataDir);
    const {job, id, run, reviews, external, stopped} = ev;
    const stageRows = ev.stages.map(s => [TITLE[s.name], LABEL[s.state], s.model ?? "—", s.tokens ?? "未知"]);
    const reviewRows = reviews.map(item => [item.key.slice(0, 12), LABEL[item.state], item.model, item.tokens ?? "未知"]);
    return [
        "# SayHi AI 开发交付报告",
        "作业 " + requestId + (stopped ? "（已请求停止）" : "") + "　·　Hub " + (safeName(run?.status) ? run.status : LABEL.pending),
        "基线提交 " + job.base + "　·　任务 " + (id || LABEL.pending),
        "## Pi 三角色发言与用量\n\n" + piSection(run),
        "## 客户端交接\n\n" + table(["阶段", "结果与正文", "模型", "Token"], stageRows),
        "## Claude Code 实际补丁复核\n\n" + (reviews.length
            ? table(["审查摘要前 12 位", "复核回执", "模型", "Token"], reviewRows) : "尚无候选记录。"),
        "外部已记录小计 " + external + " Token，含上面各次已关联的复核。Kun 按线程统计，其他客户端计入缓存读写。未知用量不补零。",
        "## 编译、批准与历史发布\n\n" + releaseSection(ev.release),
        "复核回执只说明客户端已回复。查看公开发言和逐步明细",
        id ? "`node scripts/handoff-report.mjs " + id + " --dialogue`" : "尚未取得任务编号。"
    ].join("\n\n");
}

export function renderDeliveryReport({requestId, jobDir, dataDir}) {
    try {
        return compose(requestId, jobDir, dataDir);
    } catch {
        throw new Error("无法核对本机交付记录，请检查作业编号、回执关联和数据目录");
    }
}
