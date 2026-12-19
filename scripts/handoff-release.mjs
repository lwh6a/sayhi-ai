// 本机发布步骤。每次只处理明确批准的候选树，不运行聊天内容、不自动合并。
import {spawnSync} from "node:child_process";
import {randomUUID} from "node:crypto";
import {existsSync, mkdtempSync, realpathSync, rmSync} from "node:fs";
import {dirname, join} from "node:path";
import {fileURLToPath} from "node:url";
import {digest} from "./handoff-evidence.mjs";
import {read, stop} from "./handoff-chain.mjs";
import {saveExclusive} from "./handoff-guard.mjs";

export const repo = realpathSync(join(dirname(fileURLToPath(import.meta.url)), ".."));
export const hash = value => digest(JSON.stringify(value));

export function checkStopped(dir) {
    if (existsSync(join(dir, "stop.json"))) stop("本地作业已停止，已发出的请求仅收尾，不再开始新阶段");
}

// 不把本次操作的 Hub、Platform 和 GitHub 令牌传给模型或构建进程。
export function childEnvironment() {
    const env = {...process.env};
    for (const key of Object.keys(env)) {
        if (key.startsWith("SAYHI_") && key !== "SAYHI_DATA_DIR") delete env[key];
    }
    delete env.GITHUB_TOKEN;
    delete env.GH_TOKEN;
    delete env.GITHUB_MCP_PAT;
    return env;
}

function invoke(program, args, options = {}) {
    const result = spawnSync(program, args, {cwd:repo, encoding:"utf8", maxBuffer:32 * 1024 * 1024,
        env:childEnvironment(), ...options});
    if (result.status !== 0) {
        if (program === process.execPath && result.stderr) process.stderr.write(result.stderr);
        stop(program === "git" ? "Git 操作未确认，请检查连接、权限和分支状态" : "未能完成候选操作");
    }
    return result.stdout;
}

export const git = (...args) => invoke("git", args).trim();

export function candidate(id, action, ...args) {
    return JSON.parse(invoke(process.execPath, ["scripts/handoff-git.mjs", id, action, ...args]));
}

// 只展开已确认的 Git 树。候选区内被忽略的配置、target 和未跟踪文件不能混进构建。
function compile(dir, review) {
    const destination = mkdtempSync(join(dir, "build-"));
    const attempt = "maven-" + randomUUID();
    const options = ["-o", "-B", "-ntp", "-DskipTests", "clean", "package"];
    try {
        const archive = invoke("git", ["archive", "--format=tar", review.tree], {encoding:null});
        invoke("tar", ["-xf", "-", "-C", destination], {input:archive});
        const result = spawnSync("mvn", options, {cwd:destination, env:childEnvironment(),
            encoding:"utf8", maxBuffer:16 * 1024 * 1024});
        const log = result.stdout || "";
        const success = result.status === 0 && log.includes("[INFO] BUILD SUCCESS")
            && log.includes(":testCompile ") && log.includes("Tests are skipped.");
        const summary = log.split(/\r?\n/).filter(line =>
            /^\[INFO\] (sayhi[^ ]+ \.+ SUCCESS|Tests are skipped|--- compiler:.*:testCompile |BUILD |Total time:)/.test(line));
        const check = {reviewId:review.reviewId, tree:review.tree, args:options, exitCode:result.status,
            signal:result.signal, success, at:new Date().toISOString(), summary};
        saveExclusive(join(dir, attempt + ".json"), check);
        if (!success) stop("离线编译失败，未批准提交。请在候选目录检查 Maven 依赖和源码后重新审查");
        return {attempt, checkSha:hash(check)};
    } finally {
        rmSync(destination, {recursive:true, force:true});
    }
}

export function approve(dir, id, reviewId, title) {
    if (!/^[a-f0-9]{64}$/.test(reviewId) || !title?.trim() || title !== title.trim() || title.length > 160 || /[\r\n]/.test(title)) {
        stop("请提供已审查的完整 reviewId 和单行公开提交标题");
    }
    const build = join(dir, "build.json");
    if (existsSync(build)) {
        const saved = read(build);
        if (saved.reviewId !== reviewId || saved.title !== title) stop("已有其他批准记录");
        return verifyBuild(dir, id, hash(saved));
    }
    const request = join(dir, "compiled-" + reviewId + ".json");
    if (!existsSync(request)) {
        const review = candidate(id, "review");
        if (review.reviewId !== reviewId) stop("差异已变化，请重新核对 reviewId");
        checkStopped(dir);
        saveExclusive(request, {reviewId, title, ...compile(dir, review)});
    }
    const evidence = read(request);
    if (evidence.title !== title || evidence.reviewId !== reviewId) stop("请使用原批准标题和摘要");
    checkStopped(dir);
    const approved = candidate(id, "approve", reviewId, title);
    const record = {...evidence, id, commit:approved.commit, tree:approved.tree, target:approved.target, base:approved.base};
    saveExclusive(build, record);
    return verifyBuild(dir, id, hash(record));
}

function verifyBuild(dir, id, buildId) {
    const record = read(join(dir, "build.json"));
    if (hash(record) !== buildId || record.id !== id || !/^maven-[a-f0-9-]{36}$/.test(record.attempt)) {
        stop("请核对本轮的完整构建摘要");
    }
    const check = read(join(dir, record.attempt + ".json"));
    const approved = candidate(id, "verify", record.reviewId);
    if (!check.success || check.exitCode !== 0 || check.tree !== approved.tree || check.reviewId !== approved.reviewId
            || hash(check) !== record.checkSha || git("log", "-1", "--format=%s", approved.commit) !== record.title
            || ["tree", "commit", "base", "target"].some(k => record[k] !== approved[k])) {
        stop("审批、编译和候选提交不一致，拒绝发布");
    }
    return {...record, buildId};
}

function checkOrigin(repository) {
    if (!/^[a-zA-Z0-9][\w-]*\/[a-zA-Z0-9][\w.-]*$/.test(repository)) stop("请填写 GitHub 的 owner/repo");
    const urls = ["git@github.com:", "https://github.com/", "ssh://git@github.com/"]
        .flatMap(prefix => [prefix + repository, prefix + repository + ".git"]);
    for (const args of [[], ["--push"]]) {
        const url = git("remote", "get-url", ...args, "--all", "origin");
        if (!urls.includes(url)) stop("请核对 origin 的读取和推送目的地，要求单一的 GitHub 仓库");
    }
}

function remoteHead(branch) {
    const result = git("ls-remote", "--heads", "origin", "refs/heads/" + branch);
    return result ? result.split("\t")[0] : null;
}

function approval(file, record) {
    if (!existsSync(file)) saveExclusive(file, record);
    if (hash(read(file)) !== hash(record)) stop("原发布意图与本次不一致");
}

// 推送只针对一个新候选分支。曾发起推送时，先向 GitHub 核对原提交，无法确认就停下。
export function publish(dir, id, buildId, repository) {
    const build = verifyBuild(dir, id, buildId);
    checkOrigin(repository);
    const head = "sayhi/dev-" + build.commit.slice(0, 16);
    const base = build.target;
    if (head === base || remoteHead(base) !== build.base) stop("远端目标分支与受审基线不符");
    const record = {buildId, repository, base, head, commit:build.commit, title:build.title,
        body:"本次变更已核对候选差异并通过 Maven 编译与打包。按项目约定跳过测试。"};
    const intent = join(dir, "push-intent.json");
    const prior = existsSync(intent);
    const current = remoteHead(head);
    if (current && current !== build.commit) stop("远端候选分支已被其他提交占用");
    if (!current && prior) stop("推送有发起记录但远端未查到相同提交，请先人工核对");
    checkStopped(dir);
    approval(intent, record);
    if (!current) {
        checkStopped(dir);
        git("push", "--no-follow-tags", "origin", build.commit + ":refs/heads/" + head);
    }
    if (remoteHead(head) !== build.commit) stop("尚未确认远端候选提交，请核对后再继续");
    approval(join(dir, "pushed.json"), record);
    return {...record, publishId:hash(record)};
}

// 本机可以只推分支，使用 GitHub 连接器建单，再运行 pr 核对。私有仓库需要显式提供令牌。
// 不带 body 时只发 GET；sync-pr 复用本函数做只读查询，不进入建单路径。
export async function github(path, body) {
    const headers = {Accept:"application/vnd.github+json"};
    if (process.env.SAYHI_GITHUB_TOKEN) headers.Authorization = "Bearer " + process.env.SAYHI_GITHUB_TOKEN;
    if (body) headers["Content-Type"] = "application/json";
    const response = await fetch("https://api.github.com/repos/" + path, {
        headers, method:body ? "POST" : "GET", redirect:"error", signal:AbortSignal.timeout(30000),
        body:body ? JSON.stringify(body) : undefined
    });
    if (!response.ok) stop("GitHub 返回 HTTP " + response.status + "，请先核对原分支和 PR");
    return response.json();
}

export async function pullRequest(dir, id, publishId) {
    const data = read(join(dir, "pushed.json"));
    if (hash(data) !== publishId || hash(read(join(dir, "push-intent.json"))) !== publishId) {
        stop("请核对实际推送的完整 publishId");
    }
    const build = verifyBuild(dir, id, data.buildId);
    const {base, head, title, body, commit, repository} = data;
    checkOrigin(repository);
    if (build.commit !== commit || build.target !== base || build.title !== title ||
            remoteHead(head) !== commit || remoteHead(base) !== build.base) stop("远端分支与批准内容不一致");
    const owner = repository.split("/")[0];
    const path = repository + "/pulls";
    const query = new URLSearchParams({state:"all", base, head:owner + ":" + head});
    const matches = await github(path + "?" + query);
    if (!Array.isArray(matches) || matches.length > 1) stop("匹配的 PR 不唯一，请在 GitHub 核对");
    let pr = matches[0];
    if (!pr) {
        const intent = join(dir, "pr-intent.json");
        if (existsSync(intent) || existsSync(join(dir, "pr.json"))) stop("已有建单痕迹，请核对 GitHub，未重复创建");
        if (!process.env.SAYHI_GITHUB_TOKEN) stop("请用 GitHub 连接器创建上述 PR，或仅为 pr 命令提供 SAYHI_GITHUB_TOKEN");
        checkStopped(dir);
        saveExclusive(intent, {publishId, at:new Date().toISOString()});
        pr = await github(path, {base, head, title, body});
    }
    if (pr.head?.ref !== head || pr.head?.sha !== commit || pr.base?.ref !== base || pr.base?.sha !== build.base
            || pr.head.repo?.full_name !== repository || pr.base.repo?.full_name !== repository
            || !Number.isSafeInteger(pr.number)) stop("PR 的仓库、候选或基线不匹配，请人工核对");
    const record = {publishId, url:"https://github.com/" + repository + "/pull/" + pr.number,
        commit, head, base, repository};
    approval(join(dir, "pr.json"), record);
    return {...record, state:pr.state};
}
