"use strict";
const $ = id => document.getElementById(id);
const names = {pm:"产品经理", backend:"后端工程师", qa:"QA 工程师"};
const states = {QUEUED:"排队中", RUNNING:"回复中", SUCCEEDED:"已完成", FAILED:"失败", INTERRUPTED:"已中断",
    PENDING_APPROVAL:"待审批", REJECTED:"已驳回"};
const projectPath = location.pathname.startsWith("/projects/") ? location.pathname : "";
const baseUrl = projectPath + "/api/v1";
const num = n => n.toLocaleString("zh-CN");
const time = iso => new Date(iso).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false});
const active = status => ["RUNNING","QUEUED","PENDING_APPROVAL"].includes(status);
const pageSize = 15;
const completed = new Map();
let threadId = "", refreshTimer, page = 0, visible = pageSize;
let files = [], pending = null, sending = false;
let canSend = true;
let config;

async function api(path, data) {
    const options = {};
    if (data !== undefined) {
        options.method = "POST";
        if (data instanceof FormData) {
            options.body = data;
        } else {
            options.headers = {"Content-Type":"application/json"};
            options.body = JSON.stringify(data);
        }
    }
    const response = await fetch(baseUrl + path, options);
    if (response.status === 401 && projectPath) {
        location.replace("/");
        throw new Error("请重新登录管理平台");
    }
    if (response.status === 204) return;
    if (response.status === 413) throw new Error("文件过大，单个文件不超过 10 MB，合计不超过 20 MB");
    if (response.ok && response.headers.get("Content-Type")?.startsWith("text/plain")) return response.text();
    const result = await response.json();
    if (!response.ok) throw new Error(result.detail || result.message || "请求失败，请检查 Hub");
    return result;
}

function error(message = "") {
    $("error").textContent = message;
    $("error").hidden = !message;
}

function append(parent, tag, text, className) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    parent.append(node);
    return node;
}

function navigate(thread = "") {
    const hash = thread ? "#" + thread : "#new";
    if (location.hash === hash) load().catch(e => error(e.message));
    else location.hash = hash;
}

function shortTitle(title) {
    const first = title.split(/[，。！？\n]/, 1)[0];
    return first.length >= 8 ? first : title;
}

function renderThreads(threads) {
    $("threads").replaceChildren();
    for (const t of threads) {
        const button = append($("threads"), "button", undefined, t.threadId === threadId ? "active" : "");
        append(button, "span", shortTitle(t.title));
        append(button, "small", time(t.updatedAt) + (t.closed ? " · 已关闭" : ""));
        button.onclick = () => navigate(t.threadId);
    }
}

function renderThread(detail) {
    const closed = detail.thread.closed;
    const waiting = detail.runs.some(r => r.status === "PENDING_APPROVAL");
    $("title").textContent = shortTitle(detail.thread.title) + (closed ? " · 已关闭" : "");
    $("close").hidden = closed || config.canSubmit === false;
    $("close").disabled = detail.runs.some(r => active(r.status));
    $("dialogue").href = baseUrl + "/threads/" + detail.thread.threadId + "/dialogue";
    $("dialogue").hidden = false;
    $("composer").hidden = $("privacy").hidden = closed || waiting || !canSend;
    $("sessions").replaceChildren();
    if (detail.sessions.length) append($("sessions"), "b", "会话累计 token");
    for (const s of detail.sessions) {
        const label = (names[s.role] || s.role) + " · " + s.exchanges + " 次 · " + num(s.sessionTokens);
        const node = append($("sessions"), "span", label + (s.active ? "" : " · 历史"));
        node.title = "会话累计 token · " + s.sessionId;
    }
}

function renderStep(parent, step, run, open) {
    const article = append(parent, "article", undefined, step.role);
    const header = append(article, "div", undefined, "line");
    append(header, "h3", names[step.role] || step.role);
    if (step.status !== "SUCCEEDED") append(header, "small", states[step.status]);
    append(header, "small", num(step.usage.total) + " token");
    if (step.answer) {
        if (canSend && [...$("mode").options].some(option => option.value === step.role)) {
            const ask = append(header, "button", "追问", "ask");
            ask.onclick = () => {
                chooseMode(step.role);
                $("prompt").focus();
                $("prompt").scrollIntoView({block:"nearest"});
            };
        }
        const body = append(article, "div", undefined, "answer");
        for (const chunk of step.answer.split(/(\*\*[^*\n]+\*\*|`[^`\n]+`)/g)) {
            if (chunk.startsWith("**") && chunk.endsWith("**")) append(body,"strong",chunk.slice(2,-2));
            else if (chunk.startsWith("`") && chunk.endsWith("`")) append(body,"code",chunk.slice(1,-1));
            else body.append(chunk);
        }
    }
    const details = append(article, "details");
    details.dataset.id = run.runId + "-" + step.stepNo;
    details.open = open.has(details.dataset.id);
    append(details, "summary", "查看输入、模型和用量");
    const u = step.usage;
    append(details, "p", "输入 " + num(u.input) + "　输出 " + num(u.output) + "　缓存读 " + num(u.cacheRead)
        + "　缓存写 " + num(u.cacheWrite) + "　模型响应 " + step.modelCalls + " 次　工具 " + step.toolCalls + " 次", "metrics");
    append(details, "pre", "会话 " + step.sessionId + "\n模型 " + (step.model || "等待响应")
        + "\n累计 " + num(step.previousTokens) + " → " + num(step.sessionTokens) + " token"
        + "\n代码 " + run.codeSha.slice(0,12) + "　角色 " + run.agentSha.slice(0,12) + "　Pi " + run.piVersion
        + "\n本轮 " + run.runId + "\n\n" + step.prompt);
}

function renderRun(run, open) {
    const turn = document.createElement("section");
    turn.className = "turn";
    turn.id = "run-" + run.runId;
    const user = append(turn, "div", undefined, "user");
    const type = run.type === "REVIEW" ? "三角色评审" : names[run.role] || run.role;
    append(user, "small", time(run.createdAt) + "　我 → " + type);
    append(user, "div", run.message, "request");
    const base = baseUrl + "/runs/" + run.runId;
    for (const file of run.attachments) {
        const link = append(user, "a", file.name + " · " + num(file.characters) + " 字符 ↗", "file");
        link.href = base + "/attachments/" + file.fileNo;
        link.target = "_blank";
        link.rel = "noopener";
        link.title = "查看提取的正文";
    }
    for (const step of run.steps) renderStep(turn, step, run, open);
    if (run.error) append(turn, "p", run.error, "bad");
    const footer = append(turn, "div", undefined, "line actions");
    if (run.status !== "SUCCEEDED") {
        const status = append(footer, "span", states[run.status], active(run.status) ? "active" : "bad");
        status.setAttribute("role", "status");
    }
    if (run.status === "PENDING_APPROVAL") {
        append(footer, "small", "通过后才会调用模型，审批前暂停追问");
        if (projectPath) append(footer, "a", "查看审批").href = "/#approvals";
    }
    let stats = "本轮 " + num(run.usage.total) + " token";
    if (run.finishedAt) stats += " · " + ((Date.parse(run.finishedAt) - Date.parse(run.createdAt))/1000).toFixed(1) + " 秒";
    append(footer, "small", stats);
    if (!active(run.status)) {
        const report = append(footer, "a", "本轮报告 ↗");
        report.href = base + "/report.html";
        report.target = "_blank";
        report.rel = "noopener";
        const download = append(footer, "a", "下载本轮");
        download.href = base + "/report";
        download.download = "";
    }
    return turn;
}

// 已完成的消息在当前话题内复用，轮询只读取仍在变化的轮次。
async function refresh(version, action = "poll", anchor = "") {
    clearTimeout(refreshTimer);
    const detail = await api("/threads/" + threadId);
    if (version !== page) return;
    const runs = detail.runs;
    const from = runs.findIndex(r => r.runId === anchor);
    if (from >= visible) visible = from + 1;
    const recent = runs.slice(0, visible).reverse();
    const updates = await Promise.all(recent.filter(r => !completed.has(r.runId)).map(r => api("/runs/" + r.runId)));
    if (version !== page) return;

    const body = $("body");
    const stick = body.scrollHeight - body.clientHeight - body.scrollTop < 90;
    const previousHeight = body.scrollHeight;
    const previousTop = body.scrollTop;
    const open = new Set([...$("history").querySelectorAll("details[open]")].map(node => node.dataset.id));
    const cards = new Map(completed);
    for (const run of updates) {
        const card = renderRun(run, open);
        cards.set(run.runId, card);
        if (!active(run.status)) completed.set(run.runId, card);
    }

    renderThread(detail);
    $("history").replaceChildren(...recent.map(r => cards.get(r.runId)));
    for (const ask of $("history").querySelectorAll(".ask")) ask.hidden = $("composer").hidden;
    $("older").hidden = runs.length <= visible;
    if (action === "open") {
        const last = runs[0];
        chooseMode(last?.type === "ASK" ? last.role : "REVIEW");
        if (from > 0) $("run-" + anchor).scrollIntoView({block:"start"});
        else body.scrollTop = body.scrollHeight;
    } else if (action === "older") {
        body.scrollTop = previousTop + body.scrollHeight - previousHeight;
    } else if (stick) {
        body.scrollTop = body.scrollHeight;
    } else {
        body.scrollTop = previousTop;
    }
    if (runs.some(r => active(r.status))) {
        refreshTimer = setTimeout(() => refresh(version).catch(e => error(e.message)), 2000);
    }
}

async function load() {
    const version = ++page;
    clearTimeout(refreshTimer);
    error();
    $("composer").hidden = $("privacy").hidden = true;
    $("close").hidden = $("older").hidden = $("dialogue").hidden = true;
    const threads = await api("/threads");
    if (version !== page) return;
    const [route, anchor] = location.hash.slice(1).split("/");
    const next = route === "new" ? "" : route || threads[0]?.threadId || "";
    if (next !== threadId) {
        $("prompt").value = "";
        resetFiles();
        completed.clear();
        visible = pageSize;
        $("history").replaceChildren();
    }
    threadId = next;
    renderThreads(threads);
    $("sessions").replaceChildren();
    $("intro").hidden = !!threadId;
    if (threadId) {
        $("title").textContent = "加载中…";
        if (!threads.some(t => t.threadId === threadId)) {
            $("title").textContent = "话题不存在";
            return;
        }
        await refresh(version, "open", anchor);
    } else {
        $("title").textContent = "新建话题";
        $("composer").hidden = $("privacy").hidden = !canSend;
        chooseMode("REVIEW");
        if (canSend) $("prompt").focus();
    }
}

function resetFiles() {
    files = [];
    pending = null;
    $("files").value = "";
    $("attachments").replaceChildren();
}

async function preview(file) {
    $("filename").textContent = file.name;
    $("text").textContent = "";
    $("previewInfo").textContent = "本机解析中…";
    $("preview").showModal();
    const data = new FormData();
    data.append("file", file, file.name);
    const version = ++previewVersion;
    try {
        const text = await api("/attachments/preview", data);
        if (version !== previewVersion) return;
        $("text").textContent = text;
        $("previewInfo").textContent = "已提取 " + num(text.length) + " 字符 · 仅在本机预览，尚未发送给模型";
    } catch (e) {
        if (version === previewVersion) $("previewInfo").textContent = e.message;
    }
}

let previewVersion = 0;
$("dismiss").onclick = () => $("preview").close();
$("preview").onclose = () => {
    previewVersion++;
    $("text").textContent = "";
};

function renderFiles() {
    pending = null;
    $("attachments").replaceChildren();
    for (const [index, file] of files.entries()) {
        const chip = append($("attachments"), "span", undefined, "file");
        const show = append(chip, "button", file.name + " · 预览");
        show.type = "button";
        show.onclick = () => preview(file);
        const remove = append(chip, "button", "×");
        remove.type = "button";
        remove.title = "移除 " + file.name;
        remove.setAttribute("aria-label", remove.title);
        remove.onclick = () => {
            if (sending) return;
            files.splice(index, 1);
            error();
            renderFiles();
        };
    }
}

function addFiles(selected) {
    if (sending || $("composer").hidden || !selected.length) return;
    const next = [...files, ...selected];
    if (next.some(f => !/\.(docx|pdf|md|markdown|txt|csv)$/i.test(f.name))) {
        return error("支持 DOCX、文字型 PDF、MD、TXT 和 CSV。其他格式可先导出为 PDF。");
    }
    if (next.some(f => !f.size || f.size > 10 * 1024 * 1024)) {
        return error("文件不能为空，单个文件不能超过 10 MB。");
    }
    if (next.length > 5 || next.reduce((n, f) => n + f.size, 0) > 20 * 1024 * 1024) {
        return error("每轮最多上传 5 个文件，合计不超过 20 MB。");
    }
    error();
    files = next;
    renderFiles();
}

$("attach").onclick = () => $("files").click();
$("files").onchange = event => {
    addFiles(event.target.files);
    event.target.value = "";
};
document.addEventListener("dragover", event => {
    if (!event.dataTransfer.types.includes("Files")) return;
    event.preventDefault();
    $("composer").classList.add("dragging");
});
document.addEventListener("dragleave", event => {
    if (!event.relatedTarget) $("composer").classList.remove("dragging");
});
document.addEventListener("drop", event => {
    event.preventDefault();
    $("composer").classList.remove("dragging");
    addFiles(event.dataTransfer.files);
});

$("new").onclick = () => navigate();
$("sample").onclick = () => {
    $("prompt").value = "笔记列表增加「只看收藏」开关。请评审它如何与关键词搜索、归档状态和排序配合，并给出验收场景。";
    $("mode").value = "REVIEW";
    $("prompt").focus();
};
$("older").onclick = () => {
    visible += pageSize;
    refresh(++page, "older").catch(e => error(e.message));
};
$("close").onclick = async () => {
    if (!confirm("关闭后仍能查阅记录，不能再向该话题提问。确认关闭？")) return;
    try {
        await api("/threads/" + threadId + "/close", {});
        await load();
    } catch (e) { error(e.message); }
};

$("composer").onsubmit = async event => {
    event.preventDefault();
    if (sending || $("composer").hidden || !canSend) return;
    const mode = $("mode").value, message = $("prompt").value.trim();
    if (!message && !files.length) return error("请输入问题或添加附件。");
    const payload = {threadId:threadId || null, type:mode === "REVIEW" ? "REVIEW" : "ASK", message};
    if (mode !== "REVIEW") payload.role = mode;
    const key = JSON.stringify(payload);
    if (pending?.key !== key) pending = {key, requestId:crypto.randomUUID()};
    const request = {requestId:pending.requestId, ...payload};
    let data = request;
    if (files.length) {
        data = new FormData();
        data.append("request", new Blob([JSON.stringify(request)], {type:"application/json"}));
        for (const file of files) data.append("files", file, file.name);
    }
    const current = threadId;
    error();
    sending = true;
    $("submit").textContent = files.length ? "解析中…" : "提交中…";
    $("submit").disabled = $("attach").disabled = $("mode").disabled = $("prompt").readOnly = true;
    try {
        const accepted = await api("/runs", data);
        if (threadId !== current) return;
        resetFiles();
        $("prompt").value = "";
        history.replaceState(null, "", "#" + accepted.threadId);
        await load();
        $("prompt").focus();
    } catch (e) {
        if (threadId === current) error(e.message);
    } finally {
        sending = false;
        updateMode();
        $("submit").disabled = $("attach").disabled = $("mode").disabled = $("prompt").readOnly = false;
    }
};

function chooseMode(value) {
    $("mode").value = value;
    if ($("mode").selectedIndex < 0 && $("mode").options.length) $("mode").selectedIndex = 0;
    updateMode();
}

function updateMode() {
    const mode = $("mode").value === "REVIEW" ? config.reviewMode : config.askMode;
    $("submit").textContent = mode === "APPROVAL" ? "提交审批" : "发送";
    $("privacy").textContent = mode === "APPROVAL" ? "审批通过后才会发送给模型 · 经授权的审批人可查看附件正文"
        : "本话题可继续引用附件正文 · 发送会调用模型并消耗额度";
}

async function init() {
    $("platformBack").hidden = !projectPath;
    config = await api("/project");
    $("project").textContent = config.projectId + " · " + config.environment;
    if (config.allowReview === false) $("mode").replaceChildren();
    if (config.askMode !== "DISABLED") {
        for (const role of config.roles) $("mode").add(new Option(names[role] || role, role));
    }
    canSend = config.canSubmit !== false && $("mode").options.length > 0;
    $("mode").onchange = updateMode;
    if (!canSend) {
        $("new").hidden = $("sample").hidden = true;
        $("introText").textContent = "当前项目或账号仅可查阅历史记录。";
        $("intro").querySelector("h2").textContent = "项目会话";
    }
    window.addEventListener("hashchange", () => load().catch(e => error(e.message)));
    await load();
}
init().catch(e => error(e.message));
