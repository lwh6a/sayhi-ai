import { realpathSync } from "node:fs";
import { resolve, sep } from "node:path";

// Pi 只加载这一个扩展。Hub 在发出 prompt 前通过 get_commands 确认它已注册。
export default function (pi) {
    const roots = [process.cwd(), process.env.SAYHI_DEFINITIONS].map(path => realpathSync(path));
    const files = new Set((process.env.SAYHI_ATTACHMENTS || "").split("\n").filter(Boolean).map(path => realpathSync(path)));
    const tools = new Set(["read", "grep", "find", "ls"]);
    pi.on("tool_call", event => {
        const blocked = { block: true, reason: "只允许读取本次评审的代码、项目文档和已授权的附件正文" };
        if (!tools.has(event.toolName)) return blocked;
        try {
            const path = realpathSync(resolve(event.input.path || "."));
            const attachment = files.has(path) && (event.toolName === "read" || event.toolName === "grep");
            if (!attachment && !roots.some(root => path === root || path.startsWith(root + sep))) return blocked;
            event.input.path = path;
        } catch {
            return { block: true, reason: "目标文件不在本次评审快照中，请用 find 查找" };
        }
    });
    pi.registerCommand("sayhi-read-scope", { description: "只读评审路径检查", handler: async () => {} });
}
