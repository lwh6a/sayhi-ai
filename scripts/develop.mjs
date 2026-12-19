// 由项目维护者从终端发起。作业单只声明需求与授权范围，模型输出不能变成命令或发布参数。
import {spawnSync} from "node:child_process";
import {existsSync, mkdirSync, readFileSync} from "node:fs";
import {join, relative, resolve, sep} from "node:path";
import {setTimeout as pause} from "node:timers/promises";
import {dataRoot, digest, matchesBinding, stageOrder, stageTokens, UUID, validText} from "./handoff-evidence.mjs";
import {allowedRun, filesOf, folder, read, stop, verifyHandoff} from "./handoff-chain.mjs";
import {saveExclusive, unlockRun, withRunLock} from "./handoff-guard.mjs";
import {editableSource, inspectSnapshots} from "./handoff-snapshot.mjs";
import {hubClient} from "./handoff-hub.mjs";
import {critique, critiques, requireCritique} from "./handoff-client.mjs";
import {approve, candidate, checkStopped, childEnvironment, git, hash, publish, pullRequest, repo} from "./handoff-release.mjs";
import {renderDeliveryReport} from "./handoff-delivery.mjs";
import {renderBoard} from "./handoff-board.mjs";
import {syncPr} from "./handoff-pr.mjs";

process.umask(0o077);
const help = "用法 node scripts/develop.mjs start 作业单.json 或 <requestId> status|resume [--to-review]|stop|review|critique|approve|publish|pr|sync-pr|unlock|report|board|scope|adopt|step";
const fields = ["requestId", "message", "sources", "files", "implementation", "runTokenLimit", "externalTokenLimit", "requireCodeReview"];

function validate(plan) {
    if (!plan || Object.keys(plan).some(k => !fields.includes(k))) stop("作业单含未知字段，请核对开发指南");
    if (!validText(plan.message) || !validText(plan.implementation)) stop("请填写 message 和 implementation");
    if (plan.requireCodeReview !== undefined && typeof plan.requireCodeReview !== "boolean") stop("requireCodeReview 须为布尔值");
    for (const list of [plan.sources, plan.files]) {
        if (!Array.isArray(list) || !list.length || !list.every(name => validText(name) && editableSource(name))) {
            stop("sources 与 files 只允许项目公开源码相对路径");
        }
    }
    for (const key of ["externalTokenLimit", "runTokenLimit"]) {
        if (plan[key] !== undefined && (!Number.isSafeInteger(plan[key]) || plan[key] <= 0)) stop(key + " 须为正整数");
    }
}

function connection() {
    const env = process.env;
    return {mode:env.SAYHI_MODE || "standalone", hubPort:Number(env.SAYHI_HUB_PORT || 8098),
        platformPort:Number(env.SAYHI_PLATFORM_PORT || 8099),
        projectKey:(env.SAYHI_PROJECT_ID || "sayhi-ai") + "~" + (env.SAYHI_ENVIRONMENT || "local")};
}

function ensureBase(job) {
    if (git("rev-parse", "HEAD") !== job.base || git("symbolic-ref", "--short", "HEAD") !== job.target
            || git("status", "--porcelain", "--untracked-files=all")) {
        stop("目标分支、提交或工作区有变化。请核对本地改动和原作业，不自动重置");
    }
}

function acceptedId(dir, job) {
    const file = join(dir, "accepted.json");
    if (!existsSync(file)) return null;
    const saved = read(file);
    if (saved.jobSha !== hash(job) || !UUID.test(saved.runId)) stop("作业与已受理任务不一致");
    return saved.runId;
}

async function submit(dir, job, hub) {
    const file = join(dir, "accepted.json");
    ensureBase(job);
    checkStopped(dir);
    const {requestId, message, runTokenLimit} = job.plan;
    const {runId, threadId} = await hub.submit({requestId, message, runTokenLimit, type:"COLLAB"});
    saveExclusive(file, {runId, threadId, jobSha:hash(job), at:new Date().toISOString()});
    return runId;
}

function validateRun(job, run) {
    if (!matchesBinding(job, run)) {
        stop("Hub 提交人、会话、需求或快照与受理记录不符");
    }
    if (run.requestId !== job.plan.requestId || run.message !== job.plan.message || run.type !== "COLLAB"
            || (job.plan.runTokenLimit && !(run.runTokenLimit > 0 && run.runTokenLimit <= job.plan.runTokenLimit))
            || run.projectId + "~" + run.environment !== job.connection.projectKey
            || !Array.isArray(run.attachments) || run.attachments.length) {
        stop("Hub 返回的需求、项目或工作方式与本机作业不一致");
    }
    return run;
}

function savedRun(data, id) {
    const file = join(data, "runs", id, "run.json");
    return existsSync(file) ? read(file) : null;
}

// Hub 已经受理，复用同一 run。在任何一步中断都只能重核原绑定，不能走 submit。
function adopt(data, dir, key, input) {
    const {base, target, profile} = input;
    if (!validText(profile) || digest(profile) !== input.binding?.profileSha) stop("本机实施范围与摘要不符");
    // 不依赖 Java Map 的迭代顺序，重启后同一份绑定仍生成同一个摘要。
    const ordered = value => Object.fromEntries(Object.keys(value).sort().map(key => [key, value[key]]));
    const binding = ordered(input.binding);
    if (!UUID.test(binding.runId) || !UUID.test(binding.threadId)) stop("需要原始任务和会话编号");
    const run = allowedRun(data, binding.runId);
    const plan = {...ordered(JSON.parse(profile)), requestId:key, message:run.message, requireCodeReview:true};
    if (run.runTokenLimit > 0) plan.runTokenLimit = run.runTokenLimit;
    validate(plan);
    const job = {plan, connection:connection(), base, target, binding};
    checkExpected(job);
    validateRun(job, run);
    if (run.steps.some(s => s.usageState !== "FINAL" || s.status !== "SUCCEEDED")) stop("模型步骤未完整结算");
    ensureBase(job);
    const check = candidate(run.runId, "check");
    if (check.base !== base || !plan.sources.every(name => check.paths.includes(name))) stop("受审文件与基线不符");
    const file = join(dir, "job.json");
    if (!existsSync(file)) saveExclusive(file, job);
    if (hash(read(file)) !== hash(job)) stop("同一编号已经绑定其他作业");
    const {runId, threadId} = run;
    const saved = acceptedId(dir, job);
    if (!saved) saveExclusive(join(dir, "accepted.json"), {runId, threadId, jobSha:hash(job), at:new Date().toISOString()});
    if (saved && (saved !== runId || read(join(dir, "accepted.json")).threadId !== threadId)) stop("作业受理记录冲突");
    return {requestId:key, runId, threadId, jobSha:hash(job)};
}

async function waitForReview(data, dir, job, id, hub) {
    for (;;) {
        checkStopped(dir);
        const local = savedRun(data, id);
        if (local?.status === "SUCCEEDED") {
            const run = validateRun(job, allowedRun(data, id));
            if (run.steps.some(s => s.usageState !== "FINAL" || s.status !== "SUCCEEDED")) stop("模型步骤未完整结算");
            return run;
        }
        const run = validateRun(job, await hub.get(id));
        if (run.status === "SUCCEEDED") {
            // Hub 先落库，再原子发布 run.json。只等待本机回执，避免轮询远端或重发需求。
            for (let i = 0; i < 30 && savedRun(data, id)?.status !== "SUCCEEDED"; i++) {
                checkStopped(dir);
                await pause(500);
            }
            if (savedRun(data, id)?.status !== "SUCCEEDED") stop("等待本机 run.json，请核对数据目录后续接");
            continue;
        }
        if (!["QUEUED", "RUNNING"].includes(run.status)) {
            stop("Hub 状态 " + run.status + "。请在工作页处理，不重复提交或自动审批");
        }
        await pause(2000);
    }
}

// 停止旗标不等待作业锁。已经放行的 CLI 调用可结算，Hub 则按当前领取号请求停止。
async function stopJob(data, dir, job, hub) {
    const file = join(dir, "stop.json");
    if (!existsSync(file)) saveExclusive(file, {at:new Date().toISOString()});
    const id = acceptedId(dir, job);
    if (!id) return {stopped:true, hub:"尚未取得回执，请核对 Hub 项目任务"};
    const local = savedRun(data, id);
    const run = validateRun(job, local?.status === "SUCCEEDED" ? local : await hub.get(id));
    return {stopped:true, hub:await hub.stop(run)};
}

function report(data, dir, id) {
    const opt = file => existsSync(join(dir, file)) ? read(join(dir, file)) : null;
    const run = id && savedRun(data, id);
    const receipts = [];
    let total = 0;
    for (const stage of stageOrder(id && join(data, "handoff", id))) {
        if (!id) break;
        const files = filesOf(join(data, "handoff", id), stage);
        const result = existsSync(files.result) ? read(files.result) : null;
        if (!result && !existsSync(files.start) && !existsSync(files.input)) continue;
        const tokens = stageTokens(stage, result);
        if (tokens !== null) total += tokens;
        receipts.push({stage, status:result?.status || "UNCONFIRMED", tokens});
    }
    const reviews = critiques(dir);
    for (const review of reviews) if (review.tokens !== null) total += review.tokens;
    const build = opt("build.json");
    const pushed = opt("pushed.json");
    return {runId:id, stopped:!!opt("stop.json"), lock:opt("handoff-lock.json"), hub:run?.status,
        piTokens:run?.usage?.total, receipts, reviews, externalRecorded:total, build, buildId:build && hash(build),
        pushed, publishId:pushed && hash(pushed), pr:opt("pr.json")};
}

// 自动模式仍逐阶段核对全部前序材料。已有发起记录的阶段由 handoff.mjs 的原恢复流程处理。
function dispatch(dir, job, id, stage, used) {
    const {externalTokenLimit, sources, files, implementation} = job.plan;
    if (externalTokenLimit && used >= externalTokenLimit) stop("外部客户端 Token 已达软上限，未发起下一次调用");
    ensureBase(job);
    const check = candidate(id, "check");
    if (check.base !== job.base || !sources.every(name => check.paths.includes(name))) {
        stop("请确认 Hub 快照中包含所有获准的复核文件，并与作业基线一致");
    }
    const brief = "只处理本阶段，使用中文。不要委派、调用终端、访问网络或执行测试。";
    let note;
    if (stage === "kun") {
        const excerpts = sources.map(name => {
            const code = git("show", check.base + ":" + name);
            return "## " + name + "\n" + (code.length <= 6500 ? code : code.slice(0, 6500) + "\n[本文件后续内容已省略]");
        });
        note = "只根据附文源码和三方讨论做设计，不调用工具。\n" + excerpts.join("\n");
    } else if (stage === "claude") {
        note = "请核实方案与实际源码的差异和实现边界。只读复核，不使用工具。";
    } else {
        note = "只用内置文件工具编辑当前副本。仅允许修改以下文件\n" + files.join("\n") + "\n" + implementation;
    }
    const args = ["scripts/handoff.mjs", id, stage];
    if (stage === "claude") args.push(...sources);
    checkStopped(dir);
    const result = spawnSync(process.execPath, args, {cwd:repo, stdio:["ignore", "ignore", "inherit"],
        env:{...childEnvironment(), SAYHI_HANDOFF_NOTE:brief + note}});
    if (result.status !== 0) stop(stage + " 未确认完成，请核对 handoff-report.mjs。未推进后续阶段");
    ensureBase(job);
}

function prepareReview(data, dir, job, id) {
    ensureBase(job);
    const {out, run} = verifyHandoff(data, id);
    validateRun(job, run);
    for (const stage of stageOrder(out)) {
        if (stageTokens(stage, read(filesOf(out, stage).result)) === null) stop(stage + " 用量不完整，暂停审查");
    }
    const {changes} = inspectSnapshots(join(out, "planning"), join(out, "implementation"), run);
    if (changes.some(change => !job.plan.files.includes(change.path))) stop("客户端修改超出作业单授权范围，未导入");
    checkStopped(dir);
    if (!existsSync(join(data, "git", id, "prepare.json"))) candidate(id, "prepare");
    checkStopped(dir);
    const review = candidate(id, "review");
    if (review.base !== job.base || review.target !== job.target) stop("候选与作业单的目标分支不符");
    if (review.paths.some(path => !job.plan.files.includes(path) && !/^docs\/[a-z-]+\.md$/.test(path))) {
        stop("候选含作业单之外的源码。请在候选工作树核对，作业只允许另补充 docs 下的说明");
    }
    const file = join(dir, "review-" + review.reviewId + ".json");
    const record = {jobSha:hash(job), runId:id, reviewId:review.reviewId, patchSha:review.patchSha};
    if (!existsSync(file)) saveExclusive(file, record);
    if (hash(read(file)) !== hash(record)) stop("候选与原审查记录不一致");
    return {...review, requireCodeReview:needsCritique(job, review)};
}

function needsCritique(job, review) {
    // Hub 的每次交付必须复核，包含已有复核回执的候选。
    return Boolean(job.binding || job.plan.requireCodeReview || review.paths.some(path => path.startsWith("scripts/")));
}

function requireReview(dir, job, id, reviewId) {
    if (!/^[a-f0-9]{64}$/.test(reviewId)) stop("请填写完整的 reviewId");
    const file = join(dir, "review-" + reviewId + ".json");
    if (!existsSync(file)) stop("请先用本作业的 review 命令审查候选");
    const record = read(file);
    const review = read(join(dataRoot(), "git", id, "review-" + reviewId + ".json"));
    if (record.jobSha !== hash(job) || record.runId !== id || record.reviewId !== reviewId
            || hash(review) !== reviewId || review.runId !== id || record.patchSha !== review.patchSha) {
        stop("作业与审查记录不符");
    }
    if (needsCritique(job, review)) {
        requireCritique(dir, record);
        if (job.binding) {
            const sha = checkReviewSession(dir, id, reviewId);
            if (process.env.SAYHI_DEV_EXPECT_CRITIQUE && process.env.SAYHI_DEV_EXPECT_CRITIQUE !== sha) {
                stop("补丁复核回执与工作台确认的版本不一致");
            }
        }
    }
}

function checkReviewSession(dir, id, reviewId) {
    const out = join(dataRoot(), "handoff", id);
    const receipt = read(join(dir, "critique-" + reviewId + ".json"));
    const sessions = ["claude", "implement"].map(stage => read(filesOf(out, stage).result).sessionId);
    sessions.push(receipt.sessionId);
    if (!sessions.every(validText) || new Set(sessions).size !== 3) stop("设计复核、实施、补丁复核需要独立会话");
    return hash(receipt);
}

async function resume(data, dir, job, id, hub, automatic, through) {
    if (job.binding) validateRun(job, allowedRun(data, id));
    else await waitForReview(data, dir, job, id, hub);
    if (existsSync(join(dir, "build.json"))) return report(data, dir, id);
    let used = 0;
    const out = join(data, "handoff", id);
    const sequence = stageOrder(out);
    if (through && !sequence.includes(through)) stop("与已绑定的实施阶段不符");
    for (const stage of sequence) {
        const files = filesOf(out, stage);
        const missing = !existsSync(files.result);
        if (missing) {
            if (through && through !== stage) stop("前序阶段尚未完成");
            if (existsSync(files.start) || existsSync(files.input) || existsSync(files.history)) {
                stop("阶段已有未核对的调用记录，请先按交接指南核对。本次没有重发");
            }
            dispatch(dir, job, id, stage, used);
        }
        verifyHandoff(data, id, stage);
        const tokens = stageTokens(stage, read(files.result));
        if (tokens === null) stop(stage + " 用量未知或不完整，暂停后续调用");
        used += tokens;
        if (through === stage || (missing && !automatic)) return {runId:id, stage, tokens, externalRecorded:used, history:files.history};
    }
    return {externalRecorded:used, ...prepareReview(data, dir, job, id)};
}

async function main() {
    const [name, action, ...args] = process.argv.slice(2);
    if (!name || !action) stop(help);
    const start = name === "start";
    const plan = start ? read(resolve(action)) : null;
    if (start) validate(plan);
    const key = start ? plan.requestId : name;
    if (!validText(key) || key === "start" || !/^[a-z0-9][a-z0-9-]{0,79}$/.test(key)) stop("请使用小写字母、数字和短横线组成的 requestId");
    const data = dataRoot();
    if (!start && action === "board" && args.length <= 1) {
        return renderBoard({requestId:key, jobDir:join(data, "development", key), dataDir:data, reviewId:args[0]});
    }
    const dir = join(data, "development", key);
    // report 只读本机记录：在 Git、Hub 和作业锁之前分流，不启动子进程，也不写回执。Markdown 由维护者自行保存。
    if (!start && action === "report") {
        if (args.length) stop(help);
        process.stdout.write(renderDeliveryReport({requestId:key, jobDir:dir, dataDir:data}) + "\n");
        return;
    }
    if (process.env.GIT_DIR || process.env.GIT_WORK_TREE || process.env.GIT_INDEX_FILE
            || git("rev-parse", "--show-toplevel") !== repo) stop("请从自评仓库的普通 Git 工作区启动");
    if (!start && action === "scope" && !args.length) {
        const profile = JSON.parse(readFileSync(0, "utf8"));
        validate({...profile, message:"scope", requestId:key});
        const target = git("symbolic-ref", "--short", "HEAD");
        const base = git("rev-parse", "HEAD");
        ensureBase({target, base});
        for (const name of profile.sources) git("cat-file", "-e", base + ":" + name);
        return {base, target};
    }
    const adopting = !start && action === "adopt";
    if (start || adopting) {
        if (args.length) stop(help);
        if (!relative(repo, dir).startsWith(".." + sep)) git("check-ignore", "-q", "--", relative(repo, dir) + sep);
        if (!existsSync(join(data, "development"))) mkdirSync(join(data, "development"));
        folder(join(data, "development"));
        if (!existsSync(dir)) mkdirSync(dir);
    }
    folder(join(data, "development"));
    folder(dir);
    if (adopting) {
        return withRunLock(dir, key, () => {
            checkStopped(dir);
            return adopt(data, dir, key, JSON.parse(readFileSync(0, "utf8")));
        });
    }
    const file = join(dir, "job.json");
    if (start && !existsSync(file)) {
        const job = {plan, connection:connection(), base:git("rev-parse", "HEAD"), target:git("symbolic-ref", "--short", "HEAD")};
        ensureBase(job);
        hubClient(job.connection);
        saveExclusive(file, job);
    }
    const job = read(file);
    checkExpected(job);
    if (start && job.binding) stop("Hub 作业只能通过 adopt 绑定，不能重新提交");
    if (job.plan.requestId !== key || start && hash(job.plan) !== hash(plan)) stop("已有同编号的其他作业");
    const hub = hubClient(job.connection);
    if (!start && action === "unlock" && args.length === 1) {
        unlockRun(dir, key, args[0]);
        return {requestId:key, unlocked:true};
    }
    if (!start && action === "status" && !args.length) {
        const id = acceptedId(dir, job);
        const state = report(data, dir, id);
        if (id && (!state.hub || ["PENDING_APPROVAL", "QUEUED", "RUNNING", "WAITING_USER"].includes(state.hub))) {
            const run = validateRun(job, await hub.get(id));
            state.hub = run.status;
            state.piTokens = run.usage.total;
        }
        return state;
    }
    if (!start && action === "stop" && !args.length) return stopJob(data, dir, job, hub);
    return withRunLock(dir, key, async () => {
        checkStopped(dir);
        const existing = acceptedId(dir, job);
        if (!start && !existing) stop("提交尚未确认。核对原 Hub 后使用同一作业单 start");
        const id = existing || await submit(dir, job, hub);
        if (job.binding && (job.binding.runId !== id || job.binding.threadId !== read(join(dir, "accepted.json")).threadId)) {
            stop("原任务绑定不一致");
        }
        if (start) {
            if (existsSync(join(dir, "stop.json"))) return stopJob(data, dir, job, hub);
            return {requestId:key, runId:id, status:validateRun(job, await hub.get(id)).status};
        }
        if (action === "resume" && (!args.length || args.length === 1 && args[0] === "--to-review")) {
            return resume(data, dir, job, id, hub, args.length === 1);
        }
        if (action === "step" && args.length === 1 && job.binding && ["kun", "claude", "implement"].includes(args[0])) {
            return resume(data, dir, job, id, hub, false, args[0]);
        }
        if (action === "review" && !args.length) return prepareReview(data, dir, job, id);
        if (action === "critique" && args.length === 1) {
            const review = prepareReview(data, dir, job, id);
            if (review.reviewId !== args[0]) stop("请核对要送审的完整 reviewId");
            const state = report(data, dir, id);
            const unknown = [...state.receipts, ...state.reviews].some(row => row.tokens === null);
            const result = critique(dir, review, unknown ? null : state.externalRecorded, job.plan.externalTokenLimit);
            if (job.binding) checkReviewSession(dir, id, args[0]);
            return result;
        }
        if (action === "approve" && args.length === 2) {
            ensureBase(job);
            requireReview(dir, job, id, args[0]);
            return approve(dir, id, ...args);
        }
        if (action === "publish" && args.length === 2 || action === "pr" && args.length === 1) {
            requireReview(dir, job, id, read(join(dir, "build.json")).reviewId);
            return action === "publish" ? publish(dir, id, ...args) : pullRequest(dir, id, ...args);
        }
        // 只读核对已绑定的 PR：不校验工作区、不比较基线，也不进入建单、推送、合并或部署路径。
        if (action === "sync-pr" && !args.length) return syncPr(dir, id);
        stop(help);
    });
}

function checkExpected(job) {
    if (process.env.SAYHI_DEV_EXPECT_JOB && process.env.SAYHI_DEV_EXPECT_JOB !== hash(job)) {
        stop("开发作业与 Hub 保存的绑定不符");
    }
}

try {
    const result = await main();
    if (result !== undefined) console.log(JSON.stringify(result, null, 2));
} catch (error) {
    console.error(error.constructor === Error && !error.code ? error.message : "操作未确认，请检查本机作业文件、依赖和连接");
    process.exitCode = 1;
}
