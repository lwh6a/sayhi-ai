// 执行入口和只读报告共用相同的路径、身份和回执判定。此模块没有写入或客户端调用。
import {createHash} from "node:crypto";
import {lstatSync, realpathSync} from "node:fs";
import {dirname, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";

export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const stages = {
    kun: {stem:"02-kun", history:"02-Kun设计.md"},
    claude: {stem:"03-claude", history:"03-Claude-Code复核.md"},
    implement: {stem:"04-implement", history:"04-Claude-Code实施.md"},
    minimax: {stem:"04-minimax", history:"04-MiniMax-Code实施.md"}
};

// 旧交接按原客户端的凭据核对。只要已有实施尝试，就不自动换客户端重新收费。
export function stageOrder(out) {
    const presentFile = file => {
        const stat = lstatSync(file, {throwIfNoEntry:false});
        if (stat && (!stat.isFile() || realpathSync(file) !== file)) throw new Error("实施记录路径异常");
        return !!stat;
    };
    const present = name => ["-input.md", "-start.json", ".json"].some(ext =>
        presentFile(join(out, "records", stages[name].stem + ext))) || presentFile(join(out, "history", stages[name].history));
    const legacy = out && present("minimax");
    if (legacy && present("implement")) throw new Error("存在两套实施回执，请核对原始交接");
    return ["kun", "claude", legacy ? "minimax" : "implement"];
}

export function dataRoot() {
    const project = join(dirname(fileURLToPath(import.meta.url)), "..");
    const path = resolve(project, process.env.SAYHI_DATA_DIR || ".local/self");
    if (!lstatSync(path).isDirectory()) throw new Error("数据根须为本机目录");
    return realpathSync(path);
}

export const digest = text => createHash("sha256").update(text).digest("hex");
export const validText = text => typeof text === "string" && text.trim().length > 0;

export function matchesBinding(job, run) {
    if (!job.binding) return true;
    const keys = ["runId", "threadId", "submittedBy", "codeSha", "agentSha", "configHash"];
    return validText(run?.message) && digest(run.message) === job.binding.messageSha
        && keys.every(key => validText(job.binding[key]) && job.binding[key] === run[key]);
}

export function bodyOf(stage, result) {
    if (stage === "kun") {
        const replies = result?.replies;
        if (!Array.isArray(replies) || !replies.every(text => typeof text === "string")) return null;
        return replies.join("\n\n");
    }
    return stage === "minimax" ? result?.output : result?.result;
}

// 旧记录可以查看。执行和修复还需要新的调用凭据，不能根据已保存正文反推进程退出状态。
export function succeeded(stage, result) {
    if (!validText(bodyOf(stage, result))) return false;
    if (stage === "kun") return result.status === "completed" && validText(result.id) && validText(result.turnId);
    const exit = result.execution;
    if (exit?.exitCode !== 0 || exit.signal !== null || exit.errorCode || !validText(result.sessionId)) return false;
    if (stage === "claude" || stage === "implement") return result.status === "success" && result.isError === false;
    return result.status === "succeeded" && validText(result.runId);
}

export function sameAttempt(id, stage, result, start) {
    const ref = result?.handoff;
    return start?.runId === id && start.stage === stage && UUID.test(start.attemptId)
        && ref?.runId === id && ref.stage === stage && ref.attemptId === start.attemptId
        && validText(start.inputSha) && ref.inputSha === start.inputSha;
}

// 阶段用量只做整数核对，不读文件：缺字段、负数、非安全整数或前后矛盾一律返回 null，由调用方按未知冻结。
const tokenCount = value => (Number.isSafeInteger(value) && value >= 0 ? value : null);

function tokenSum(values) {
    const parts = values.map(tokenCount);
    if (parts.includes(null)) return null;
    const total = parts.reduce((sum, part) => sum + part, 0);
    return Number.isSafeInteger(total) ? total : null;
}

export function stageTokens(stage, result) {
    const usage = result?.usage;
    if (!usage || typeof usage !== "object") return null;
    if (stage === "kun") return tokenCount(usage.total_tokens);
    if (stage === "claude" || stage === "implement") {
        return tokenSum([usage.input_tokens, usage.output_tokens,
            usage.cache_read_input_tokens, usage.cache_creation_input_tokens]);
    }
    if (stage !== "minimax" || result.usageIncomplete !== false || result.usageTotalIncludesCacheRead !== true) return null;
    const total = tokenSum([usage.inputTokens, usage.outputTokens, usage.cacheReadTokens,
        usage.cacheWriteTokens === undefined ? 0 : usage.cacheWriteTokens]);
    return total !== null && tokenCount(usage.totalTokens) === total ? total : null;
}
