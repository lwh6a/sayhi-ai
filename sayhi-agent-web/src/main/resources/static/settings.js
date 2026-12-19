"use strict";

const settings = $("settings");
const memoryForm = $("memoryForm");
const routineForm = $("routineForm");
const fields = routineForm.elements;
const kinds = {HEARTBEAT:"心跳", CRON:"定时", EVENT:"事件"};
const deliveries = {LOCAL:"仅本机", PENDING:"等待通知", SENT:"已通知", QUIET:"无事静默", STOPPED:"通知已停止"};
const connections = {OFF:"未启用", CONNECTING:"连接中", WAITING_BOT:"已连接，等待确认机器人身份",
    BINDING:"等待配置群和成员", CONNECTED:"已连接",
    RECONNECTING:"重新连接中", CLOSED:"已断开", ERROR:"连接失败"};
let editedMemory = {};
let rules = [];
let runtime;
let updating = false;

function settingsError(message = "") {
    $("settingsError").textContent = message;
    $("settingsError").hidden = !message;
    if (message) $("settingsError").scrollIntoView({block:"nearest"});
}

function settingsTab(memory) {
    $("memoryTab").setAttribute("aria-pressed", String(memory));
    $("routineTab").setAttribute("aria-pressed", String(!memory));
    $("memoryPanel").hidden = !memory;
    $("routinePanel").hidden = memory;
    settingsError();
}

function showRuntime() {
    const node = $("runtime");
    node.replaceChildren();
    append(node, "b", runtime.mode === "STANDALONE" ? "独立运行" : runtime.registered ? "已注册到平台" : "等待注册");
    append(node, "span", "飞书 · " + (connections[runtime.feishu] || runtime.feishu));
    append(node, "span", "事件入口 · " + (runtime.events ? "已配置" : "未配置"));
    append(node, "span", "通知群 · " + (runtime.notifications ? "已指定" : "未指定"));
    append(node, "span", runtime.zone + " · 心跳 " + runtime.heartbeatHours);
}

function editMemory(entry = {}) {
    editedMemory = entry;
    memoryForm.elements.audience.value = entry.audience || "project";
    memoryForm.elements.content.value = entry.content || "";
    $("memorySource").textContent = entry.sourceRun
        ? "来自任务 " + entry.sourceRun.slice(0, 8) + "，请提炼为 1200 字以内的约定后保存。" : "";
}

function renderMemories(entries) {
    const list = $("memories");
    list.replaceChildren();
    append(list, "p", entries.length ? "每次最多读取最近 8 条适用记忆，合计约 4000 字。" : "还没有记忆。可以从群聊结论中提取约定。");
    for (const entry of entries) {
        const card = append(list, "div", undefined, "entry");
        const line = append(card, "div", undefined, "line");
        append(line, "b", names[entry.audience] || "全部角色");
        append(line, "button", "编辑").onclick = () => {
            editMemory(entry);
            memoryForm.elements.content.focus();
        };
        append(line, "button", "删除").onclick = () => {
            if (confirm("删除这条记忆？已经写入历史会话的内容会保留。")) updateSettings(async () => {
                await api("/memories/" + entry.id, undefined, "DELETE");
                if (editedMemory.id === entry.id) editMemory();
            });
        };
        append(card, "p", entry.content);
        append(card, "small", entry.author + " · " + time(entry.updatedAt));
    }
}

function showTrigger() {
    const kind = fields.kind.value;
    const heartbeat = kind === "HEARTBEAT";
    const event = kind === "EVENT";
    $("scheduleField").hidden = fields.schedule.disabled = event;
    $("eventPath").hidden = !event;
    $("eventPath").textContent = "POST /api/v1/events/" + (fields.ruleName.value || "规则名");
    $("scheduleLabel").textContent = heartbeat ? "间隔（1 到 1440 分钟）" : "Spring Cron（六段，秒位为 0）";
    fields.instruction.required = !heartbeat;
    for (const option of fields.target.options) option.disabled = heartbeat && !!teamModes[option.value];
    if (heartbeat && teamModes[fields.target.value]) fields.target.value = "backend";
    $("routineHelp").textContent = {
        HEARTBEAT:"仅用一个角色。留空或仅写 # 注释时跳过，正常时回复 HEARTBEAT_OK 并静默。",
        CRON:"按 Hub 时区运行。例如 0 0 9 * * MON-FRI 表示工作日早上 9 点。",
        EVENT:"外部系统向 Hub 提交事件 ID 与正文。启用前请先配置 SAYHI_EVENT_TOKEN。"
    }[kind];
}

function editRoutine(rule) {
    routineForm.reset();
    fields.ruleName.readOnly = !!rule;
    if (rule) {
        fields.ruleName.value = rule.name;
        fields.kind.value = rule.kind;
        fields.schedule.value = rule.schedule;
        fields.target.value = rule.role || rule.type;
        fields.instruction.value = rule.instruction;
        fields.enabled.checked = rule.enabled;
        fields.notifyGroup.checked = rule.notifyGroup;
    }
    showTrigger();
}

function renderRules() {
    const list = $("routines");
    list.replaceChildren();
    if (!rules.length) append(list, "p", "当前没有规则。新建的规则默认停用，启用后 Hub 需要保持运行。");
    const localTime = iso => new Date(iso).toLocaleString("zh-CN", {timeZone:runtime.zone, hour12:false});
    for (const status of rules) {
        const rule = status.rule;
        const card = append(list, "div", undefined, "entry");
        const line = append(card, "div", undefined, "line");
        append(line, "b", rule.name + (rule.enabled ? " · 已启用" : " · 停用"));
        append(line, "button", "编辑").onclick = () => {
            editRoutine(rule);
            fields.kind.focus();
        };
        append(line, "button", "删除").onclick = () => {
            if (confirm("删除规则 " + rule.name + "？不会取消已经提交的任务。")) updateSettings(async () => {
                await api("/routines/" + rule.name, undefined, "DELETE");
                if (fields.ruleName.value === rule.name) editRoutine();
            });
        };
        const schedule = rule.kind === "HEARTBEAT" ? "每 " + rule.schedule + " 分钟" : rule.schedule;
        append(card, "p", [kinds[rule.kind], schedule, names[rule.role] || teamModes[rule.type]].filter(Boolean).join(" · "));
        if (status.nextAt) append(card, "small", "下次 " + localTime(status.nextAt));
        if (status.lastAt) append(card, "small", "最近触发 " + localTime(status.lastAt) + " · " + status.lastResult);
        if (status.lastThread) {
            const result = append(card, "div", undefined, "line");
            append(result, "small", "上个任务 · " + states[status.lastStatus] + " · " + deliveries[status.delivery]);
            append(result, "button", "查看对话").onclick = () => {
                settings.close();
                navigate(status.lastThread + "/" + status.lastRun);
            };
        }
    }
}

async function updateSettings(change) {
    if (updating) return;
    updating = true;
    settingsError();
    const buttons = settings.querySelectorAll("button.primary, #refreshSettings, .entry button");
    buttons.forEach(button => button.disabled = true);
    try {
        if (change) await change();
        const [info, entries, tasks] = await Promise.all([api("/runtime"), api("/memories"), api("/routines")]);
        runtime = info;
        rules = tasks;
        showRuntime();
        renderMemories(entries);
        renderRules();
    } catch (e) {
        settingsError(e.message);
    } finally {
        buttons.forEach(button => button.disabled = false);
        updating = false;
    }
}

memoryForm.onsubmit = event => {
    event.preventDefault();
    updateSettings(async () => {
        await api("/memories", {id:editedMemory.id, sourceRun:editedMemory.sourceRun,
            audience:memoryForm.elements.audience.value, content:memoryForm.elements.content.value});
        editMemory();
    });
};
routineForm.onsubmit = event => {
    event.preventDefault();
    const name = fields.ruleName.value;
    if (!fields.ruleName.readOnly && rules.some(entry => entry.rule.name === name)) {
        settingsError("已有同名规则，请点击右侧的编辑或换一个名字。");
        return;
    }
    const target = fields.target.value;
    updateSettings(async () => {
        await api("/routines", {name, kind:fields.kind.value, schedule:fields.schedule.value,
            type:teamModes[target] ? target : "ASK", role:teamModes[target] ? null : target,
            instruction:fields.instruction.value, enabled:fields.enabled.checked, notifyGroup:fields.notifyGroup.checked});
        editRoutine();
    });
};
fields.kind.onchange = () => {
    fields.schedule.value = fields.kind.value === "CRON" ? "0 0 9 * * MON-FRI" : "30";
    showTrigger();
};
fields.ruleName.oninput = showTrigger;
$("clearMemory").onclick = () => editMemory();
$("clearRoutine").onclick = () => editRoutine();
$("memoryTab").onclick = () => settingsTab(true);
$("routineTab").onclick = () => settingsTab(false);
$("closeSettings").onclick = () => settings.close();
$("refreshSettings").onclick = () => updateSettings();
$("hubSettings").onclick = () => openSettings();

function openSettings(entry) {
    settingsTab(true);
    editMemory(entry);
    editRoutine();
    settings.showModal();
    settings.scrollTop = 0;
    if (entry) memoryForm.elements.content.focus();
    updateSettings();
}
