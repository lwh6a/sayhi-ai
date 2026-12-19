// 主动只读核对已绑定的 GitHub PR。只向固定的 api.github.com 发一次 GET，不创建、不写远端、不合并、不推送、不部署。
import {randomUUID} from "node:crypto";
import {renameSync, rmSync, writeFileSync} from "node:fs";
import {join} from "node:path";
import {read, stop} from "./handoff-chain.mjs";
import {github, hash} from "./handoff-release.mjs";

const REPOSITORY = /^[a-zA-Z0-9][\w-]*\/[a-zA-Z0-9][\w.-]*$/;
const SHA = /^[a-f0-9]{40}$/;
const utc = value => typeof value === "string" && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{3})?Z$/.test(value)
    && Number.isFinite(Date.parse(value));
const states = {OPEN:"进行中", MERGED:"已合入", CLOSED_UNMERGED:"已关闭，未合入"};

// 绑定只取自本机回执链：构建 → 推送意图与推送 → PR。任一环缺失或不符即无绑定，不向 GitHub 查询。
export function prBinding(id, {build, intent, pushed, pr}) {
    if (![build, intent, pushed, pr].every(v => v && typeof v === "object" && !Array.isArray(v))) return null;
    const {repository, base, head, commit} = pushed;
    const number = typeof pr.url === "string" ? pr.url.match(/\/pull\/([1-9]\d*)$/)?.[1] : null;
    const buildId = hash(build), publishId = hash(pushed);
    if (build.id !== id || pushed.buildId !== buildId || hash(intent) !== publishId || pr.publishId !== publishId
            || typeof repository !== "string" || !REPOSITORY.test(repository)
            || typeof commit !== "string" || !SHA.test(commit) || commit !== build.commit
            || typeof base !== "string" || !base || base !== build.target || base === head
            || head !== "sayhi/dev-" + commit.slice(0, 16)
            || ["repository", "base", "head", "commit"].some(key => pr[key] !== pushed[key])
            || !number || !Number.isSafeInteger(Number(number))
            || pr.url !== "https://github.com/" + repository + "/pull/" + number) return null;
    return {runId:id, buildId, publishId, number:Number(number), repository, base, head, commit};
}

// 报告只展示与同一份 PR 绑定、字段完整的本机快照。此函数不访问文件或网络。
export function checkedPr(binding, record) {
    if (!binding || record?.version !== 1 || !utc(record.checkedAt)
            || typeof record.status !== "string" || !Object.hasOwn(states, record.status)
            || Object.keys(binding).some(key => binding[key] !== record[key])) return null;
    if (record.status === "MERGED") {
        if (!utc(record.mergedAt) || typeof record.mergeCommit !== "string" || !SHA.test(record.mergeCommit)) return null;
    } else if (record.mergedAt !== null || record.mergeCommit !== null) return null;
    return states[record.status];
}

// 只核对绑定身份与状态：仓库、编号、基分支、候选分支和候选提交。不比较基线提交，也不查候选分支是否仍在。
export async function syncPr(dir, id) {
    let binding;
    try {
        const saved = name => read(join(dir, name + ".json"));
        binding = prBinding(id, {build:saved("build"), intent:saved("push-intent"), pushed:saved("pushed"), pr:saved("pr")});
    } catch {
        stop("无法读取本机发布回执，请先核对原作业，未向 GitHub 查询");
    }
    if (!binding) stop("未找到与本作业一致的构建、推送和 PR 绑定，未向 GitHub 查询");
    const {number, repository, base, head, commit} = binding;
    const pr = await github(repository + "/pulls/" + number);
    const matched = pr?.number === number && pr.base?.repo?.full_name === repository && pr.head?.repo?.full_name === repository
        && pr.base?.ref === base && pr.head?.ref === head && pr.head?.sha === commit;
    if (!matched || typeof pr.merged !== "boolean" || !["open", "closed"].includes(pr.state)
            || (pr.merged && pr.state !== "closed")) {
        stop("GitHub 的 PR 身份或状态与绑定不符，未更新核对记录");
    }
    const status = pr.merged ? "MERGED" : pr.state === "open" ? "OPEN" : "CLOSED_UNMERGED";
    // 只保存可离线核对的字段，不含标题、正文、用户信息或原始响应。
    const record = {version:1, ...binding, checkedAt:new Date().toISOString(), status,
        mergedAt:status === "MERGED" ? pr.merged_at : null, mergeCommit:status === "MERGED" ? pr.merge_commit_sha : null};
    if (!checkedPr(binding, record)) stop("GitHub 未返回完整的状态信息，未更新核对记录");
    const file = join(dir, "pr-sync.json");
    const temp = join(dir, "pr-sync-" + randomUUID() + ".json");
    try {
        writeFileSync(temp, JSON.stringify(record, null, 2) + "\n", {mode:0o600, flag:"wx", flush:true});
        renameSync(temp, file);
    } catch (error) {
        rmSync(temp, {force:true});
        throw error;
    }
    return record;
}
