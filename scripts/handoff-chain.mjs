// 有副作用的操作须先用同一套规则核对三方讨论、调用凭据和公开正文。
import {existsSync, lstatSync, readFileSync} from "node:fs";
import {basename, join} from "node:path";
import {bodyOf, digest, sameAttempt, stages, succeeded, validText} from "./handoff-evidence.mjs";

export const uncertain = "结果不明，未发新请求。请用 handoff-report.mjs 和原客户端核对，不要直接重试。";

export function stop(message) {
    throw new Error(message);
}

export function read(path) {
    if (!lstatSync(path).isFile()) stop("记录不是普通文件，请人工核对");
    return JSON.parse(readFileSync(path, "utf8"));
}

export function folder(path) {
    if (!lstatSync(path).isDirectory()) stop("资料目录异常，请人工核对");
    return path;
}

export function filesOf(out, name) {
    const {stem, history} = stages[name];
    const prefix = join(out, "records", stem);
    return {
        input:prefix + "-input.md",
        start:prefix + "-start.json",
        result:prefix + ".json",
        history:join(out, "history", history)
    };
}

export function allowedRun(data, id) {
    const directory = folder(join(folder(join(data, "runs")), id));
    const run = read(join(directory, "run.json"));
    if (run.runId !== id || run.status !== "SUCCEEDED" || !["DISCUSS", "COLLAB"].includes(run.type)
            || !["pm", "backend", "qa"].every(role => run.steps.some(s => s.role === role))) {
        stop("请先让产品、后端、QA 在本机完成一轮群聊或协作");
    }
    return run;
}

export function discussionText(run) {
    const discussion = run.steps.map(s => {
        const question = s.turn?.question;
        const reply = s.turn?.replyTo ? " 回复 #" + s.turn.replyTo : "";
        const ask = question ? "\n提问 @" + question.to + "　" + question.text : "";
        const q = run.collaboration?.questions.find(q => q.stepNo === s.stepNo);
        const decision = q ? "\n请求确认　" + q.question + "\n发起人答复　" + q.answer : "";
        const result = run.collaboration?.events.find(e => e.type === "COMPLETE" && e.stepNo === s.stepNo);
        const evidence = result ? "\n任务 " + result.taskId + " 的结论　" + result.payload : "";
        return `## #${s.stepNo} ${s.role}${reply} · ${s.usage.total} Token\n\n${s.answer}${ask}${decision}${evidence}`;
    }).join("\n\n");
    return `# 原始需求\n\n${run.message}\n\n${discussion}`;
}

export function kunFiles(records) {
    return {
        thread:join(records, "kun-thread.json"), turn:join(records, "kun-turn.json"),
        turnStart:join(records, "02-kun-turn-start.json"), verified:join(records, "02-kun-verified.json")
    };
}

export function kunRefs(records) {
    const refs = kunFiles(records);
    const thread = read(refs.thread);
    const turn = read(refs.turn);
    if (!validText(thread.id) || !validText(turn.id)) stop(uncertain);
    return {id:thread.id, turnId:turn.id, model:thread.model, providerId:thread.providerId};
}

export function localText(path) {
    if (!lstatSync(path).isFile()) stop("交接材料不是普通文件");
    return readFileSync(path, "utf8");
}

export function verifiedBody(out, name) {
    const id = basename(out);
    const files = filesOf(out, name);
    if (!existsSync(files.result) || !existsSync(files.input)) stop("前序回执或输入缺失，请先核对交接报告");
    const result = read(files.result);
    const start = existsSync(files.start) ? read(files.start) : null;
    if (!succeeded(name, result)) stop("成功条件不完整，不能补写正文或进入下一阶段");
    const body = bodyOf(name, result);
    const inputSha = digest(localText(files.input));
    if (name === "kun") {
        const records = join(out, "records");
        const {id:thread, turnId} = kunRefs(records);
        if (result.id !== thread || result.turnId !== turnId) stop("Kun 回执与原线程或轮次不一致");
        const refs = kunFiles(records);
        if (!start) {
            // 旧版未保存发起凭据。只能用本机 Kun 原轮次的 GET 复核记录补充证明。
            if (!existsSync(refs.verified)) stop("旧版 Kun 记录须先用 kun --recheck 回查原轮次");
            const checked = read(refs.verified);
            if (checked.runId !== id || checked.threadId !== thread || checked.turnId !== turnId
                    || checked.bodySha !== digest(body) || checked.inputSha !== inputSha) stop(uncertain);
            return body;
        }
        const turn = read(refs.turnStart);
        if (!sameAttempt(id, name, result, turn) || turn.threadId !== thread) stop(uncertain);
    }
    if (!sameAttempt(id, name, result, start) || start.inputSha !== inputSha) stop(uncertain);
    return body;
}

export function requireHistory(out, name) {
    const files = filesOf(out, name);
    const body = verifiedBody(out, name);
    if (!existsSync(files.history)) stop("缺少交接正文，请核对后执行 " + name + " --repair-history");
    if (localText(files.history) !== body) stop("原正文与回执不一致，拒绝进入下一阶段");
    return body;
}

/** 比对真实调用和交接正文，防止不同轮次或人工改写的产物混入候选。 */
export function verifyHandoff(data, id, through = "minimax") {
    const run = allowedRun(data, id);
    const out = folder(join(folder(join(data, "handoff")), id));
    folder(join(out, "records"));
    folder(join(out, "history"));
    const task = discussionText(run);
    if (localText(join(out, "history", "01-三方原始讨论.md")) !== task) stop("三方讨论与原任务不符");
    const receipts = [];
    const expected = [task];
    for (const name of Object.keys(stages)) {
        const files = filesOf(out, name);
        const body = requireHistory(out, name);
        const input = localText(files.input);
        if (!expected.every(text => input.includes(text))) stop(name + " 输入缺少前序材料");
        receipts.push(digest(localText(files.result)));
        expected.push(body);
        if (name === through) break;
    }
    return {run, out, evidenceSha:digest(JSON.stringify({id, discussion:digest(task), receipts}))};
}
