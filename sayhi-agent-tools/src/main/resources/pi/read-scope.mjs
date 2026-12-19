import { realpathSync } from "node:fs";
import { resolve, sep } from "node:path";

// Pi 只加载这一个扩展。Hub 在发出 prompt 前通过 get_commands 确认它已注册。
export default function (pi) {
    const roots = [process.cwd(), process.env.SAYHI_DEFINITIONS].map(path => realpathSync(path));
    const files = new Set((process.env.SAYHI_ATTACHMENTS || "").split("\n").filter(Boolean).map(path => realpathSync(path)));
    const tools = new Set(["read", "grep", "find", "ls"]);
    const role = process.env.SAYHI_DISCUSSION_ROLE;
    const collabRole = process.env.SAYHI_COLLAB_ROLE;
    const collabTools = new Set();
    if (role) registerPeerQuestion(pi, role);
    if (collabRole) registerCollabTools(pi, collabRole, collabTools);
    pi.on("tool_call", event => {
        if (role && event.toolName === "ask_peer") return;
        // 协作工具只提交结构化提议，不接触文件，也不启动任何进程。
        if (collabTools.has(event.toolName)) return;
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

// 仅返回提问草稿。Hub 在整次发言成功后决定是否派发，工具本身不启动进程、不发送网络请求。
function registerPeerQuestion(pi, role) {
    const peers = ["pm", "backend", "qa"].filter(name => name !== role);
    let asked = false;
    pi.registerTool({
        name: "ask_peer",
        label: "向同伴提问",
        description: "把一个影响结论的具体问题交给另一位评审人。每次发言最多一次，本次发言结束后再答复。",
        parameters: {
            type: "object",
            properties: {
                to: {type: "string", enum: peers, description: "pm 产品经理，backend 后端工程师，qa QA 工程师"},
                text: {type: "string", minLength: 1, maxLength: 400, description: "一个能由对方核实的问题"}
            },
            required: ["to", "text"],
            additionalProperties: false
        },
        async execute(id, {to, text}) {
            if (asked) throw new Error("本次已提问，请直接完成自己的发言。");
            const question = text.trim().replace(/\s+/gu, " ");
            if (!peers.includes(to) || !question) throw new Error("请选择另一位评审人并填写问题。");
            asked = true;
            return {
                content: [{type: "text", text: "问题已记录。现在只发表自己的判断，不等待、不模拟对方回答。"}],
                details: {to, text: question}
            };
        }
    });
}

const ROLES = ["pm", "backend", "qa"];

// 协作轮专用工具。每次 Pi 只允许提交一次结构化决定；工具不写库、不调度，
// 由 Hub 校验角色、引用、防环和限额后整批采纳或整批拒绝。
function registerCollabTools(pi, role, registered) {
    let decided = false;
    const once = () => {
        if (decided) throw new Error("本次已提交一次协作决定，请直接完成自己的发言。");
        decided = true;
    };
    const clean = value => String(value ?? "").trim().replace(/\s+/gu, " ");

    const tasks = (maxItems) => ({
        type: "array",
        minItems: 1,
        maxItems,
        items: {
            type: "object",
            properties: {
                id: {type: "string", minLength: 1, maxLength: 16, description: "本批内的临时编号，例如 a、b、c"},
                owner: {type: "string", enum: ROLES, description: "负责完成的角色"},
                goal: {type: "string", minLength: 1, maxLength: 600, description: "可验收的任务目标"},
                dependsOn: {
                    type: "array",
                    maxItems: 8,
                    items: {type: "string", minLength: 1, maxLength: 16},
                    description: "必须先成功的前置任务：只能写本批临时编号或已存在的正式编号（形如 T3）"
                }
            },
            required: ["id", "owner", "goal"],
            additionalProperties: false
        }
    });

    const normalize = (list) => {
        const seen = new Set();
        return list.map(item => {
            const id = clean(item.id);
            const goal = clean(item.goal);
            const dependsOn = (item.dependsOn || []).map(clean).filter(Boolean);
            if (!id || !goal) throw new Error("每个任务都需要临时编号和目标。");
            if (seen.has(id)) throw new Error("任务临时编号不能重复：" + id);
            seen.add(id);
            if (dependsOn.includes(id)) throw new Error("任务不能依赖自己：" + id);
            return {id, owner: item.owner, goal, dependsOn};
        });
    };

    const submit = (action, payload, reply) => {
        once();
        return {content: [{type: "text", text: reply}], details: {action, ...payload}};
    };

    pi.registerTool({
        name: "propose_tasks",
        label: "拆解任务",
        description: "仅 pm 可用。把需求拆成一批任务，声明负责人和依赖。Hub 校验通过后才会进入调度。",
        parameters: {
            type: "object",
            properties: {tasks: tasks(12)},
            required: ["tasks"],
            additionalProperties: false
        },
        async execute(id, {tasks: list}) {
            if (role !== "pm") throw new Error("只有 pm 可以拆解任务，其他角色请用 delegate 或 request_help。");
            return submit("PLAN", {tasks: normalize(list)}, "任务提议已记录，由 Hub 校验后调度。现在给出你的拆解说明，不要等待执行结果。");
        }
    });
    registered.add("propose_tasks");

    pi.registerTool({
        name: "delegate",
        label: "委派子任务",
        description: "把一个可独立的子任务交给另一位角色。委派不隐含依赖，当前任务不会等待它。",
        parameters: {
            type: "object",
            properties: {tasks: tasks(4)},
            required: ["tasks"],
            additionalProperties: false
        },
        async execute(id, {tasks: list}) {
            const batch = normalize(list);
            if (batch.some(item => item.owner === role)) throw new Error("委派只能交给其他角色。");
            return submit("DELEGATE", {tasks: batch}, "委派已记录，由 Hub 校验后调度。现在完成你自己的判断，不要代写别人的结果。");
        }
    });
    registered.add("delegate");

    pi.registerTool({
        name: "request_help",
        label: "请求协助",
        description: "需要别人先给出结果才能继续时使用。Hub 会让当前任务依赖该子任务，子任务成功后才继续。",
        parameters: {
            type: "object",
            properties: {tasks: tasks(2)},
            required: ["tasks"],
            additionalProperties: false
        },
        async execute(id, {tasks: list}) {
            const batch = normalize(list);
            if (batch.some(item => item.owner === role)) throw new Error("求助只能交给其他角色。");
            return submit("HELP", {tasks: batch}, "求助已记录。当前任务会等待该子任务成功，现在说明你需要对方核实什么。");
        }
    });
    registered.add("request_help");

    pi.registerTool({
        name: "complete_task",
        label: "完成任务",
        description: "当前任务已完成时调用，summary 写明结论与依据。",
        parameters: {
            type: "object",
            properties: {summary: {type: "string", minLength: 1, maxLength: 1200, description: "结论、依据和遗留风险"}},
            required: ["summary"],
            additionalProperties: false
        },
        async execute(id, {summary}) {
            const text = clean(summary);
            if (!text) throw new Error("请填写任务结论。");
            return submit("COMPLETE", {text}, "任务完成已记录。现在只输出结论正文。");
        }
    });
    registered.add("complete_task");

    pi.registerTool({
        name: "ask_user",
        label: "向用户提问",
        description: "缺少只有用户能决定的信息时调用。Hub 会结束本次 Pi 并等待用户补答，不要自行假设答案。",
        parameters: {
            type: "object",
            properties: {question: {type: "string", minLength: 1, maxLength: 600, description: "一个具体、可回答的问题"}},
            required: ["question"],
            additionalProperties: false
        },
        async execute(id, {question}) {
            const text = clean(question);
            if (!text) throw new Error("请填写要问用户的问题。");
            return submit("ASK_USER", {text}, "问题已记录，等待用户补答。现在只说明为什么必须由用户决定。");
        }
    });
    registered.add("ask_user");
}
