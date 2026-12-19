// 开发者本机的候选工作树。只有 merge 能改动目标分支，不执行远端操作。
import {spawnSync} from "node:child_process";
import {existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, realpathSync, unlinkSync, writeFileSync} from "node:fs";
import {dirname, join, relative, resolve, sep} from "node:path";
import {fileURLToPath} from "node:url";
import {dataRoot, digest, UUID} from "./handoff-evidence.mjs";
import {allowedRun, folder, localText, read, stop, verifyHandoff} from "./handoff-chain.mjs";
import {saveExclusive, unlockRun, withRunLock} from "./handoff-guard.mjs";
import {editableSource, inspectSnapshots, reviewFiles} from "./handoff-snapshot.mjs";

process.umask(0o077);
const [id, action, key, message] = process.argv.slice(2);
const repo = realpathSync(join(dirname(fileURLToPath(import.meta.url)), ".."));
const usage = "用法 node scripts/handoff-git.mjs <runId> check|prepare|review|status|approve|verify|merge [摘要] [提交标题]";
const branch = "handoff/" + id;
const lines = text => text.split("\0").filter(Boolean);
const hash = value => digest(JSON.stringify(value));
const head = dir => git(dir, "rev-parse", "HEAD").trim();
const current = dir => git(dir, "symbolic-ref", "--short", "HEAD").trim();
let data, directory, worktree;

function git(dir, ...args) {
    const r = spawnSync("git", ["--no-optional-locks", ...args], {
        cwd:dir, encoding:"utf8", maxBuffer:16 * 1024 * 1024
    });
    if (r.status !== 0) stop("git " + args[0] + " 失败。请检查分支、工作树和 Git 操作状态。");
    return r.stdout;
}

function clean(dir) {
    const pending = lines(git(dir, "status", "--porcelain=v1", "-z", "--untracked-files=all"));
    if (pending.length) stop("请先处理工作区改动 " + JSON.stringify(pending.slice(0, 12)));
    for (const name of ["MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-apply", "rebase-merge", "sequencer"]) {
        if (existsSync(resolve(dir, git(dir, "rev-parse", "--git-path", name).trim()))) {
            stop("请先结束进行中的 Git 操作 " + name);
        }
    }
}

function evidence() {
    const {run, out, evidenceSha} = verifyHandoff(data, id);
    const {before, after, changes} = inspectSnapshots(join(out, "planning"), join(out, "implementation"), run);
    return {before, after, record:{runId:id, codeSha:run.codeSha, agentSha:run.agentSha, evidenceSha, changes}};
}

// 自评是部分源码的内容指纹，不代表某个 Git 提交。只从实际 Git 对象取基线。
function checkBase(base, before, changes) {
    const tracked = new Map();
    for (const entry of lines(git(repo, "ls-tree", "-rz", base))) {
        const path = entry.slice(entry.indexOf("\t") + 1);
        const key = path.toLowerCase();
        if (tracked.has(key)) stop("Git 路径存在大小写冲突 " + JSON.stringify(path));
        tracked.set(key, {path, mode:entry.slice(0, 6)});
    }
    const conflicts = [];
    for (const [path, content] of before) {
        const file = tracked.get(path.toLowerCase());
        if (file?.path !== path || file.mode !== "100644" || git(repo, "cat-file", "blob", base + ":" + path) !== content.toString("utf8")) {
            conflicts.push(path);
        }
    }
    for (const file of changes) {
        if (file.status === "A" && tracked.has(file.path.toLowerCase())) conflicts.push(file.path);
        let parent = dirname(file.path);
        while (parent !== ".") {
            if (tracked.has(parent.toLowerCase())) conflicts.push(parent);
            parent = dirname(parent);
        }
    }
    if (conflicts.length) stop("快照与 Git 基线冲突 " + JSON.stringify(conflicts));
}

function prepare() {
    if (existsSync(join(directory, "prepare.json")) || existsSync(worktree)) stop("候选已存在，请先查看 status");
    const {before, after, record} = evidence();
    const base = head(repo);
    const target = current(repo);
    checkBase(base, before, record.changes);
    git(repo, "worktree", "add", "-b", branch, worktree, base);
    clean(worktree);
    for (const file of record.changes) {
        const path = join(worktree, file.path);
        if (file.status !== "A") {
            if (!lstatSync(path).isFile() || realpathSync(path) !== path || !readFileSync(path).equals(before.get(file.path))) {
                stop("候选文件与受审基线不一致 " + file.path);
            }
        }
        if (file.status === "D") unlinkSync(path);
        else {
            mkdirSync(dirname(path), {recursive:true});
            if (realpathSync(dirname(path)) !== dirname(path)) stop("候选目录异常 " + file.path);
            writeFileSync(path, after.get(file.path), {flag:file.status === "A" ? "wx" : "w"});
        }
    }
    saveExclusive(join(directory, "prepare.json"), {...record, target, base, branch, repo});
    return {runId:id, target, base, branch, worktree, changes:record.changes};
}

function loadBase() {
    const base = read(join(directory, "prepare.json"));
    if (base.repo !== repo || base.branch !== branch || base.runId !== id || !/^[0-9a-f]{40,64}$/.test(base.base)) {
        stop("工作树绑定信息有误");
    }
    folder(worktree);
    const common = dir => git(dir, "rev-parse", "--path-format=absolute", "--git-common-dir").trim();
    if (common(worktree) !== common(repo) || git(worktree, "rev-parse", "--show-toplevel").trim() !== worktree
            || current(worktree) !== branch) stop("候选分支或工作树已变更");
    return base;
}

function verifyBase(base) {
    const {record} = evidence();
    if (hash({...record, target:base.target, base:base.base, branch, repo}) !== hash(base)) {
        stop("交接证据或副本在准备候选后发生变化");
    }
    const actual = head(repo);
    if (current(repo) !== base.target || actual !== base.base) {
        const paths = lines(git(repo, "diff", "--name-only", "-z", base.base, actual));
        stop("目标分支已变化，预期 " + base.target + " " + base.base + "，实际 " + actual
            + "。变更路径 " + JSON.stringify(paths.slice(0, 20)));
    }
    clean(repo);
}

// 允许复核人在候选区同步修改公开说明。Agent 副本的导入范围始终由 editableSource 限制。
function checkPath(path) {
    if (!editableSource(path) && !/^docs\/[a-z-]+\.md$/.test(path) && path !== "deploy/README.md") {
        stop("不允许纳入候选的文件 " + JSON.stringify(path));
    }
}

function checkFiles(paths) {
    for (const name of paths) {
        checkPath(name);
        const path = join(worktree, name);
        const stat = lstatSync(path, {throwIfNoEntry:false});
        if (!stat) continue;
        if (!stat.isFile() || stat.nlink !== 1 || realpathSync(path) !== path) stop("候选不是普通文件 " + name);
        const data = readFileSync(path);
        if (data.includes(0) || !Buffer.from(data.toString("utf8")).equals(data)) stop("需要 UTF-8 文本 " + name);
    }
}

function reviewTree(base, tree) {
    const options = ["--no-ext-diff", "--no-textconv", "--no-renames", base.base, tree, "--"];
    const names = lines(git(worktree, "diff", "--name-only", "-z", ...options));
    if (!names.length) stop("没有可审查的变更");
    for (const name of names) checkPath(name);
    for (const entry of lines(git(worktree, "diff", "--raw", "-z", ...options))) {
        if (entry.startsWith(":") && !/^:(100644|000000) (100644|000000) /.test(entry)) stop("不接受文件类型或权限变化");
    }
    git(worktree, "diff", "--check", ...options);
    const patch = git(worktree, "diff", "--no-color", "--binary", "--full-index", ...options);
    const review = {runId:id, target:base.target, base:base.base, branch, tree, source:hash(base),
        paths:names, patchSha:digest(patch)};
    return {review, reviewId:hash(review), patch};
}

function review(base) {
    verifyBase(base);
    if (head(worktree) !== base.base) stop("候选分支已有提交，请核对 status");
    const paths = new Set([
        ...lines(git(worktree, "diff", "--name-only", "-z", "--no-renames", base.base)),
        ...lines(git(worktree, "diff", "--cached", "--name-only", "-z", "--no-renames")),
        ...lines(git(worktree, "ls-files", "-z", "--others", "--exclude-standard"))
    ]);
    if (!paths.size) stop("候选没有变更");
    checkFiles(paths);
    git(worktree, "add", "-A", "--", ...paths);
    const {review, reviewId, patch} = reviewTree(base, git(worktree, "write-tree").trim());
    const file = join(directory, "review-" + reviewId);
    if (!existsSync(file + ".patch")) saveExclusive(file + ".patch", patch);
    if (!existsSync(file + ".json")) saveExclusive(file + ".json", review);
    verifyReview(base, review.tree, reviewId);
    return {...review, reviewId, worktree, patch:file + ".patch"};
}

// 批准、合并时均从实际 Git 对象重新计算，不用记录文件代替当前差异。
function verifyReview(base, tree, reviewId) {
    const actual = reviewTree(base, tree);
    if (actual.reviewId !== reviewId) stop("候选内容已变化，请重新审查");
    const file = join(directory, "review-" + reviewId);
    if (hash(read(file + ".json")) !== reviewId || localText(file + ".patch") !== actual.patch) {
        stop("审查记录与实际差异不一致");
    }
    return actual.review;
}

function checkedCommit(base, reviewId) {
    clean(worktree);
    const commit = head(worktree);
    if (git(worktree, "rev-list", "--parents", "-1", commit).trim() !== commit + " " + base.base) {
        stop("候选提交不再直接基于受审版本");
    }
    const tree = git(worktree, "rev-parse", "HEAD^{tree}").trim();
    return {...verifyReview(base, tree, reviewId), reviewId, commit};
}

function approve(base, reviewId) {
    verifyBase(base);
    const intent = join(directory, "approve-" + reviewId + ".json");
    const title = message?.trim() || "Apply reviewed changes for " + id;
    if (/[\r\n]/.test(title) || title.length > 160) stop("提交标题须为单行且不超过 160 字符");
    if (head(worktree) === base.base) {
        if (git(worktree, "diff", "--name-only") || git(worktree, "ls-files", "--others", "--exclude-standard")) {
            stop("审查后新增了未暂存的改动，请重新审查");
        }
        const tree = git(worktree, "write-tree").trim();
        verifyReview(base, tree, reviewId);
        if (!existsSync(intent)) saveExclusive(intent, {runId:id, reviewId, title, at:new Date().toISOString()});
        if (read(intent).title !== title) stop("批准请求与原提交标题不符");
        git(worktree, "commit", "-m", title);
    }
    const request = read(intent);
    const approved = checkedCommit(base, reviewId);
    if (request.reviewId !== reviewId || request.runId !== id || request.title !== git(worktree, "log", "-1", "--format=%s").trim()) {
        stop("提交与本机批准请求不符");
    }
    const file = join(directory, "approved.json");
    if (!existsSync(file)) saveExclusive(file, approved);
    if (hash(read(file)) !== hash(approved)) stop("批准记录不一致");
    return approved;
}

function verifyApproved(base, reviewId) {
    const approved = checkedCommit(base, reviewId);
    if (hash(read(join(directory, "approved.json"))) !== hash(approved)) stop("缺少此候选的有效批准");
    return approved;
}

function merge(base, reviewId) {
    const approved = verifyApproved(base, reviewId);
    if (head(repo) !== approved.commit) {
        verifyBase(base);
        git(repo, "merge", "--ff-only", "--no-overwrite-ignore", approved.commit);
    }
    if (current(repo) !== base.target || head(repo) !== approved.commit) stop("请核对目标分支的实际位置");
    const file = join(directory, "merged.json");
    if (!existsSync(file)) saveExclusive(file, {...approved, mergedAt:new Date().toISOString()});
    return read(file);
}

function status() {
    const optional = name => existsSync(join(directory, name)) ? read(join(directory, name)) : null;
    const prepared = optional("prepare.json");
    const candidate = existsSync(worktree) && existsSync(join(folder(worktree), ".git"));
    const reviews = readdirSync(directory).filter(file => /^review-[0-9a-f]{64}\.json$/.test(file))
        .map(file => file.slice(7, -5));
    return {runId:id, worktree, branch, target:prepared?.target, base:prepared?.base, targetHead:head(repo),
        candidateHead:candidate ? head(worktree) : null, lock:optional("handoff-lock.json"),
        reviews, approved:optional("approved.json"), merged:optional("merged.json")};
}

async function main() {
    if (!UUID.test(id) || !["check", "prepare", "status", "review", "approve", "verify", "merge", "--unlock"].includes(action)) stop(usage);
    if (process.env.GIT_DIR || process.env.GIT_WORK_TREE || process.env.GIT_INDEX_FILE) stop("请从普通 Git 工作区执行");
    if (git(repo, "rev-parse", "--show-toplevel").trim() !== repo) stop("请使用自评仓库根目录中的脚本");
    if (["merge", "approve", "verify"].includes(action) ? !/^[0-9a-f]{64}$/.test(key) : action !== "--unlock" && key) stop(usage);
    if (process.argv.length > (action === "approve" ? 6 : 5)) stop(usage);
    data = dataRoot();
    if (action === "check") {
        const run = allowedRun(data, id);
        const planning = join(data, "handoff", id, "planning");
        const files = reviewFiles(data, existsSync(planning) ? planning : null, run);
        const base = head(repo);
        checkBase(base, files, []);
        return {base, paths:[...files.keys()]};
    }
    directory = join(data, "git", id);
    worktree = join(directory, "worktree");
    if (action === "prepare") {
        const local = relative(repo, directory);
        if (!local.startsWith(".." + sep)) git(repo, "check-ignore", "-q", "--", local + sep);
        if (!existsSync(join(data, "git"))) mkdirSync(join(data, "git"));
        folder(join(data, "git"));
        if (!existsSync(directory)) mkdirSync(directory);
    }
    folder(join(data, "git"));
    folder(directory);
    if (action === "status") return status();
    if (action === "--unlock") {
        unlockRun(directory, id, key);
        return status();
    }
    return withRunLock(directory, id, () => {
        if (action === "prepare") return prepare();
        const base = loadBase();
        if (action === "review") return review(base);
        if (action === "approve") return approve(base, key);
        if (action === "verify") {
            verifyBase(base);
            return verifyApproved(base, key);
        }
        return merge(base, key);
    });
}

try {
    console.log(JSON.stringify(await main(), null, 2));
} catch (error) {
    console.error(error.constructor === Error && !error.code ? error.message : "无法核对工作树或本机记录，请检查 status。");
    process.exitCode = 1;
}
