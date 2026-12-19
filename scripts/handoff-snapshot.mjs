// 只读比对两个交接副本：核对规划副本的双快照指纹，并列出可导入的白名单变更。不写入、不调用客户端。
import {lstatSync, readFileSync, readdirSync} from "node:fs";
import {join} from "node:path";
import {TextDecoder} from "node:util";
import {digest} from "./handoff-evidence.mjs";

const EDITABLE = [
    /^README\.md$/,
    /^scripts\/(develop\.mjs|handoff\.mjs|handoff-[a-z-]+\.mjs)$/,
    /^sayhi-agent-(api|bot|hub|platform|spring-boot-starter|tools|web|worker)\/src\/main\/java\/dev\/sayhi\/agent\/([A-Za-z0-9_]+\/)*[A-Za-z0-9_]+\.java$/,
    /^sayhi-agent-(hub|platform)\/src\/main\/resources\/schema\.sql$/,
    /^sayhi-agent-web\/src\/main\/resources\/(static\/|platform\/)?[A-Za-z0-9-]+\.(css|html|js)$/,
    /^sayhi-agent-tools\/src\/main\/resources\/pi\/read-scope\.mjs$/
];
const RESERVED = new Set(["target", "node_modules", "test"]);
const NAME = /^[A-Za-z0-9][A-Za-z0-9._-]*$/;
const DEFINITIONS = "sayhi-agents/";
const utf8 = new TextDecoder("utf-8", {fatal: true});

// 允许导入的源码范围比自评快照小，POM、角色定义等只供阅读。
export function editableSource(path) {
    return !path.split("/").some(name => RESERVED.has(name.toLowerCase())) && EDITABLE.some(rule => rule.test(path));
}

// 逐项 lstat，只收普通文件。安全文件名与拒绝链接使遍历不会越出根目录。
function scan(root, label, paths) {
    if (!lstatSync(root).isDirectory()) throw new Error(`${label} 须为普通目录`);
    const files = new Map();
    const walk = (dir, prefix) => {
        for (const name of readdirSync(dir)) {
            const path = prefix + name;
            if (!NAME.test(name)) throw new Error(label + " 含无效文件名");
            const key = path.toLowerCase();
            if (paths.has(key) && paths.get(key) !== path) throw new Error(label + " 路径大小写冲突 " + path);
            paths.set(key, path);
            const stat = lstatSync(join(dir, name));
            if (stat.isSymbolicLink()) throw new Error(`${label} 含符号链接：${path}`);
            if (stat.isDirectory()) {
                if (RESERVED.has(name.toLowerCase())) throw new Error(label + " 含保留目录 " + path);
                walk(join(dir, name), path + "/");
                continue;
            }
            if (!stat.isFile()) throw new Error(`${label} 含非普通文件：${path}`);
            if (stat.nlink !== 1) throw new Error(`${label} 含硬链接：${path}`);
            const buffer = readFileSync(join(dir, name));
            if (buffer.includes(0)) throw new Error(`${label} 含 NUL 字节：${path}`);
            try {
                utf8.decode(buffer);
            } catch {
                throw new Error(`${label} 含非法 UTF-8 文本：${path}`);
            }
            files.set(path, buffer);
        }
    };
    walk(root, "");
    return files;
}

// 与 WorkspaceProvider.snapshot 一致：按名称升序拼接 name=sha256(内容)\n 后整体取 SHA256。
function fingerprint(files, prefix, keep) {
    const lines = [...files.keys()].filter(keep).sort()
        .map(path => path.slice(prefix.length) + "=" + digest(files.get(path)) + "\n").join("");
    return lines ? digest(lines) : null;
}

function verifyFiles(before, run) {
    const code = fingerprint(before, "", path => !path.startsWith(DEFINITIONS));
    const agents = fingerprint(before, DEFINITIONS, path => path.startsWith(DEFINITIONS));
    if (!code || !agents || code !== run?.codeSha || agents !== run?.agentSha) {
        throw new Error("规划副本的双快照指纹与交接记录不一致，拒绝导入");
    }
    return before;
}

// 第一次交接前核对 Hub 的两个来源目录，后续逐阶段核对真实规划副本。
export function reviewFiles(data, planning, run) {
    const names = new Map();
    if (planning) return verifyFiles(scan(planning, "规划副本", names), run);
    if (![run.codeSha, run.agentSha].every(sha => /^[a-f0-9]{64}$/.test(sha))) throw new Error("快照指纹无效");
    const root = join(data, "workspaces");
    const files = scan(join(root, "source-" + run.codeSha), "源码", names);
    const agents = scan(join(root, "definitions-" + run.agentSha), "角色资料", new Map());
    for (const [path, content] of agents) files.set(DEFINITIONS + path, content);
    return verifyFiles(files, run);
}

export function inspectSnapshots(planning, implementation, run) {
    const paths = new Map();
    const before = verifyFiles(scan(planning, "规划副本", paths), run);
    const after = scan(implementation, "实施副本", paths);
    const changes = [];
    for (const path of [...new Set([...before.keys(), ...after.keys()])].sort()) {
        const a = before.get(path);
        const b = after.get(path);
        if (a && b && a.equals(b)) continue;
        if (!editableSource(path)) throw new Error(`变更不在可编辑白名单内：${path}`);
        changes.push({
            path,
            status: a ? (b ? "M" : "D") : "A",
            beforeSha: a ? digest(a) : null,
            afterSha: b ? digest(b) : null
        });
    }
    if (!changes.length) throw new Error("实施副本没有源码改动");
    return {before, after, changes};
}
