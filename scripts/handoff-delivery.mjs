// 只读本机记录。用固定字段和发言步号索引对话，不把需求、自由文本和构建日志带入摘要。
import {lstatSync, readFileSync, readdirSync, realpathSync} from "node:fs";
import {basename, join} from "node:path";
import {UUID, bodyOf, sameAttempt, stageTokens, stages, succeeded} from "./handoff-evidence.mjs";
import {filesOf} from "./handoff-chain.mjs";
import {hash} from "./handoff-release.mjs";
import {checkedPr, prBinding} from "./handoff-pr.mjs";

const TITLE = {kun:"Kun 设计", claude:"Claude Code 设计复核", minimax:"MiniMax Code 实施"};
const ROLES = {pm:"产品", backend:"后端", qa:"QA"};
const table = (head, rows) => ["| " + head.join(" | ") + " |", "| " + head.map(() => "---").join(" | ") + " |",
    ...rows.map(row => "| " + row.join(" | ") + " |")].join("\n");
const num = v => Number.isSafeInteger(v) && v >= 0 ? v : null;
const sha = v => typeof v === "string" && /^[a-f0-9]{40}(?:[a-f0-9]{24})?$/.test(v);
const safeName = v => typeof v === "string" && /^[\w][\w.-]{0,79}$/.test(v)
    && !/(sk-|ghp_|github_pat_|xox|AKIA|eyJ|bearer|secret|password)/i.test(v);
const models = list => [...new Set(list.filter(safeName))].join("、") || "未记录";
const missing = "未记录", pending = "结果未确认", conflict = "证据不一致", confirmed = "已确认";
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
    if (!Array.isArray(steps) || steps.some(s => !Object.hasOwn(ROLES, s?.role) || !num(s.stepNo))) return conflict;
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

function stageRow(out, name, counts) {
    if (!out) return [TITLE[name], missing, "—", "未知"];
    const files = filesOf(out, name);
    const start = load(files.start), result = load(files.result), history = load(files.history, true);
    const row = state => [TITLE[name], state, "—", "未知"];
    if ([start, result, history].includes(bad)) return row(conflict);
    if (!result) return row(start || history !== null ? pending : missing);
    if (!sameAttempt(basename(out), name, result, start)) return row(conflict);
    if (name === "kun") {
        const thread = load(join(out, "records", "kun-thread.json"));
        const turn = load(join(out, "records", "kun-turn.json"));
        if (thread?.id !== result.id || turn?.id !== result.turnId) return row(conflict);
    }
    const tokens = stageTokens(name, result);
    if (tokens !== null) counts.push(tokens);
    let state = "已记录未成功";
    if (succeeded(name, result)) {
        state = history === null ? pending : history === bodyOf(name, result) ? confirmed : conflict;
    }
    return [TITLE[name], state, models([result.model?.modelId, result.model, ...Object.keys(result.modelUsage || {})]),
        tokens ?? "未知"];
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
    const entry = {key, review:bound ? review : null, state:missing, tokens:null, model:"—"};
    if (!bound || [start, result, history].includes(bad)) {
        entry.state = conflict;
    } else if (!result) {
        if (start || history !== null) entry.state = pending;
    } else if (start?.reviewId !== key || result.reviewId !== key || start.patchSha !== review.patchSha
            || result.patchSha !== review.patchSha) {
        entry.state = conflict;
    } else {
        entry.tokens = stageTokens("claude", result);
        if (entry.tokens !== null) counts.push(entry.tokens);
        entry.model = models(Object.keys(result.modelUsage || {}));
        if (!succeeded("claude", result)) entry.state = "已记录未成功";
        else entry.state = history === null ? pending : history === result.result ? confirmed : conflict;
    }
    return entry;
}

function releaseSection(jobDir, gitDir, job, id, reviews, names) {
    const build = load(join(jobDir, "build.json"));
    const candidate = reviews.find(item => item.key === build?.reviewId);
    const review = candidate?.review;
    const compiled = review && load(join(jobDir, "compiled-" + candidate.key + ".json"));
    const approved = gitDir && load(join(gitDir, "approved.json"));
    const check = typeof build?.attempt === "string" && /^maven-[a-f0-9-]{36}$/.test(build.attempt)
        && load(join(jobDir, build.attempt + ".json"));
    const required = review && (job.plan.requireCodeReview || review.paths.some(p => p.startsWith("scripts/")));
    const reviewed = !required || (candidate.state === confirmed && candidate.tokens !== null);
    const tied = review && reviewed && build.id === id && build.base === job.base && build.target === job.target
        && build.tree === review.tree && sha(build.commit) && approved?.commit === build.commit
        && approved.tree === build.tree && approved.runId === id && approved.reviewId === build.reviewId
        && compiled?.attempt === build.attempt && compiled.reviewId === build.reviewId && compiled.checkSha === build.checkSha
        && check?.success === true && check.exitCode === 0 && check.reviewId === build.reviewId
        && check.tree === build.tree && hash(check) === build.checkSha;
    const attempted = names.some(name => /^maven-[a-f0-9-]{36}\.json$/.test(name));
    const buildState = build ? (tied ? confirmed : conflict) : attempted ? pending : missing;
    const skipped = tied && Array.isArray(check.args) && check.args.includes("-DskipTests");
    const intent = load(join(jobDir, "push-intent.json")), pushed = load(join(jobDir, "pushed.json"));
    const pr = load(join(jobDir, "pr.json")), prIntent = load(join(jobDir, "pr-intent.json"));
    const published = tied && pushed && intent && pushed !== bad && intent !== bad && hash(intent) === hash(pushed)
        && pushed.buildId === hash(build) && pushed.commit === build.commit && pushed.base === build.target
        && pushed.head === "sayhi/dev-" + build.commit.slice(0, 16);
    const binding = published && prBinding(id, {build, intent, pushed, pr});
    const receipt = load(join(jobDir, "pr-sync.json"));
    const lastStatus = checkedPr(binding, receipt);
    const status = (ok, file, start) => {
        if (ok) return "历史确认";
        if (file || start === bad) return conflict;
        return start ? pending : missing;
    };
    return table(["项目", "本机记录"], [
        ["编译与批准", buildState], ["构建", skipped ? "编译通过，按记录跳过测试" : "—"],
        ["审查摘要", tied ? build.reviewId : "—"], ["候选提交", tied ? build.commit : "—"],
        ["推送", status(published, pushed, intent)], ["远端候选分支", published ? pushed.head : "—"],
        ["PR", status(binding, pr, prIntent)], ["PR 编号", binding ? "#" + binding.number : "—"],
        ["上次核对时间（UTC）", lastStatus ? receipt.checkedAt : "—"],
        ["核对时的 PR 状态", lastStatus || (receipt === null ? "尚未核对" : conflict)],
        ["合入提交", lastStatus && receipt.mergeCommit ? receipt.mergeCommit : "—"]
    ]) + "\n\n本报告只读本机回执，不重新解析 Git 对象或构建日志。PR 状态以核对时间为准，执行 sync-pr 可主动更新。";
}

function compose(requestId, jobDir, dataDir) {
    const job = load(join(jobDir, "job.json"));
    if (job?.plan?.requestId !== requestId || !sha(job.base)) throw new Error();
    const accepted = load(join(jobDir, "accepted.json"));
    if (accepted && (typeof accepted.runId !== "string" || !UUID.test(accepted.runId) || accepted.jobSha !== hash(job))) {
        throw new Error();
    }
    const id = accepted?.runId;
    const run = id && load(join(dataDir, "runs", id, "run.json"));
    if (run && (run.runId !== id || run.threadId !== accepted.threadId || run.requestId !== requestId
            || run.message !== job.plan.message || run.type !== "COLLAB"
            || run.projectId + "~" + run.environment !== job.connection?.projectKey)) throw new Error();
    const out = id && join(dataDir, "handoff", id);
    const gitDir = id && join(dataDir, "git", id);
    const counts = [];
    const stageRows = Object.keys(stages).map(name => stageRow(out, name, counts));
    const names = readdirSync(jobDir).sort();
    const keys = new Set();
    for (const name of names) {
        const match = name.match(/^(?:review|critique)-([a-f0-9]{64})(?:\.start)?\.(?:json|md)$/);
        if (match) keys.add(match[1]);
    }
    const reviews = [...keys].sort().map(key => reviewRow(jobDir, gitDir, job, id, key, counts));
    const reviewRows = reviews.map(item => [item.key.slice(0, 12), item.state, item.model, item.tokens ?? "未知"]);
    const external = counts.length ? counts.reduce((a, b) => a + b, 0) : "未知";
    const stopped = names.includes("stop.json") ? "（已请求停止）" : "";
    return [
        "# SayHi AI 开发交付报告",
        "作业 " + requestId + stopped + "　·　Hub " + (safeName(run?.status) ? run.status : pending),
        "基线提交 " + job.base + "　·　任务 " + (id || pending),
        "## Pi 三角色发言与用量\n\n" + piSection(run),
        "## 客户端交接\n\n" + table(["阶段", "结果与正文", "模型", "Token"], stageRows),
        "## Claude Code 实际补丁复核\n\n" + (reviews.length
            ? table(["审查摘要前 12 位", "复核回执", "模型", "Token"], reviewRows) : "尚无候选记录。"),
        "外部已记录小计 " + external + " Token，含上面各次已关联的复核。Kun 按线程统计，其他客户端计入缓存读写。未知用量不补零。",
        "## 编译、批准与历史发布\n\n" + releaseSection(jobDir, gitDir, job, id, reviews, names),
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
