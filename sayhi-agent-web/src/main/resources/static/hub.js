"use strict";
const $ = id => document.getElementById(id);
const names = {pm:"产品经理", backend:"后端工程师", qa:"QA 工程师"};
const teamModes = {DISCUSS:"群聊评审", REVIEW:"顺序评审", COLLAB:"自主协作"};
const states = {QUEUED:"排队中", RUNNING:"回复中", SUCCEEDED:"已完成", FAILED:"失败", INTERRUPTED:"已中断",
    PENDING_APPROVAL:"待审批", REJECTED:"已驳回", WAITING_USER:"待补答", CANCELLED:"已终止"};
const projectPath = location.pathname.startsWith("/projects/") ? location.pathname : "";
const baseUrl = projectPath + "/api/v1";
const num = n => n.toLocaleString("zh-CN");
const time = iso => new Date(iso).toLocaleString("zh-CN",{timeZone:"Asia/Shanghai",hour12:false});
const active = status => ["RUNNING","QUEUED","PENDING_APPROVAL","WAITING_USER"].includes(status);
const pageSize = 15;
const completed = new Map();
let threadId = "", refreshTimer, page = 0, visible = pageSize;
let files = [], pending = null, sending = false;
let resumeDraft = null;
let canSend = true;
let config;
let listedThreads = [];
let focusedRunId = "";

async function api(path, data, method = "GET") {
    const options = {method};
    if (data !== undefined) {
        options.method = "POST";
        if (data instanceof FormData) {
            options.body = data;
        } else {
            options.headers = {"Content-Type":"application/json"};
            options.body = JSON.stringify(data);
        }
    }
    const response = await hubResponse(path, options);
    if (response.status === 204) return;
    if (response.headers.get("Content-Type")?.startsWith("text/plain")) return response.text();
    return response.json();
}

// 需要保留原始下载内容时也经过同一条 Hub 直连和错误处理路径。
async function hubResponse(path, options) {
    const response = await directHub.request(baseUrl + path, options);
    if (response.ok) return response;
    if (response.status === 401 && projectPath) {
        location.replace("/");
        throw new Error("请重新登录管理平台");
    }
    if (response.status === 401) throw new Error("请先取得项目访问凭据");
    if (response.status === 403 && !response.headers.get("Content-Type")?.includes("json")) {
        throw new Error("当前身份无权访问该项目");
    }
    if (response.status === 413) throw new Error("文件过大，单个文件不超过 10 MB，合计不超过 20 MB");
    const result = await response.json();
    const failure = new Error(result.detail || result.message || "请求失败，请检查 Hub");
    failure.status = response.status;
    throw failure;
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
    listedThreads = threads;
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
    const waiting = detail.runs.some(r => r.status === "PENDING_APPROVAL" || (r.type === "COLLAB" && active(r.status)));
    $("title").textContent = shortTitle(detail.thread.title) + (closed ? " · 已关闭" : "");
    $("close").hidden = closed || config.canSubmit === false;
    $("close").disabled = detail.runs.some(r => active(r.status));
    directHub.file($("dialogue"), baseUrl + "/threads/" + detail.thread.threadId + "/dialogue",
        "conversation-" + detail.thread.threadId + ".md");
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
    const turn = step.turn;
    article.id = run.runId + "-" + step.stepNo;
    const header = append(article, "div", undefined, "line");
    if (turn || run.collaboration) {
        append(header, "b", "#" + step.stepNo, "sequence");
        article.classList.toggle("conclusion", turn?.phase === "SUMMARY");
    }
    append(header, "h3", names[step.role] || step.role);
    if (turn?.phase === "OPENING") append(header, "small", "首轮观点");
    if (turn?.phase === "SUMMARY") append(header, "strong", "评审结论");
    const collaboration = run.collaboration;
    const summary = collaboration && run.status === "SUCCEEDED" && step.stepNo === run.steps.length;
    if (collaboration) {
        const task = collaboration.tasks.find(t => t.outputStep === step.stepNo);
        if (task) append(header, "small", task.taskId + " · 任务产出");
        if (step.stepNo === 1) append(header, "small", "任务拆解");
        if (summary) {
            article.classList.add("conclusion");
            append(header, "strong", "协作结论");
        }
    }
    if (turn?.replyTo) {
        const source = run.steps.find(s => s.stepNo === turn.replyTo);
        jumpTo(header, run, source, "回复 #" + source.stepNo + " " + names[source.role]);
        append(article, "blockquote", source.turn.question.text);
    }
    if (step.status !== "SUCCEEDED") append(header, "small", states[step.status]);
    append(header, "small", num(step.usage.total) + " token · " + step.usageLabel);
    if (step.answer) {
        if (config.admin && run.status === "SUCCEEDED" && (step.turn?.phase === "SUMMARY" || summary)) {
            const remember = append(header, "button", "存为记忆", "remember");
            remember.onclick = () => openSettings({sourceRun:run.runId, content:step.answer, audience:"project"});
        }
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
    if (turn?.question) {
        const question = append(article, "div", undefined, "question");
        const title = append(question, "div", undefined, "line");
        append(title, "b", "提问 @" + names[turn.question.to]);
        const reply = run.steps.find(s => s.turn?.replyTo === step.stepNo && s.status === "SUCCEEDED");
        if (reply) jumpTo(title, run, reply, "查看答复 #" + reply.stepNo);
        else append(title, "small", active(run.status) && !run.steps.some(s => s.turn.phase === "SUMMARY") ? "待回答" : "待确认");
        append(question, "p", turn.question.text);
    }
    const decision = collaboration?.questions.find(q => q.stepNo === step.stepNo);
    if (decision) {
        const panel = append(article, "div", undefined, "question");
        append(panel, "b", decision.taskId + " · 请求确认");
        append(panel, "p", decision.question);
        if (decision.answer) append(panel, "p", decision.responder + " 的补答　" + decision.answer);
    }
    const details = append(article, "details");
    details.dataset.id = article.id;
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
    const type = teamModes[run.type] || names[run.role] || run.role;
    const sender = run.submittedBy === config.account ? (config.mode === "MANAGED" ? "我" : "本机") : "项目";
    append(user, "small", time(run.createdAt) + "　" + sender + " → " + type);
    append(user, "div", run.message, "request");
    const base = baseUrl + "/runs/" + run.runId;
    for (const file of run.attachments) {
        const link = append(user, "a", file.name + " · " + num(file.characters) + " 字符 ↗", "file");
        directHub.file(link, base + "/attachments/" + file.fileNo);
        link.target = "_blank";
        link.rel = "noopener";
        link.title = "查看提取的正文";
    }
    if (run.discussion) renderDiscussion(turn, run);
    if (run.collaboration) renderCollaboration(turn, run, open);
    for (const step of run.steps) renderStep(turn, step, run, open);
    const cancelled = run.status === "CANCELLED";
    if (run.stopAt) {
        const action = cancelled ? "已停止，保留本轮发言和用量。" : "正在等待已开始的步骤收尾，期间仍可能消耗 Token。";
        append(turn, "p", run.stopBy + " 于 " + time(run.stopAt) + " 请求停止。" + action, "cancelled");
    } else if (run.error) {
        const reasons = {
            RUN_TOKEN_LIMIT_REACHED:"已达到本轮 Token 软上限，可缩小需求范围后在新话题续办。",
            PROJECT_TOKEN_LIMIT_REACHED:"项目累计 Token 已达上限，请联系管理员核对额度。",
            POLICY_UNAVAILABLE:"无法联系管理平台，后续步骤已暂停。本轮不会自动重发。",
            POLICY_CHANGED:"提交身份或执行策略已变化。请核对项目设置和授权后重新提交。"
        };
        const message = Object.hasOwn(reasons, run.error) ? reasons[run.error] : run.error;
        append(turn, "p", message, cancelled ? "cancelled" : "bad");
    }
    const footer = append(turn, "div", undefined, "line actions");
    if (config.admin) {
        const audit = append(footer, "button", "操作记录");
        audit.onclick = () => showAudit(run.runId);
    }
    if (run.status !== "SUCCEEDED") {
        let label = states[run.status];
        if (run.stopAt) label = cancelled ? "已停止" : "停止中";
        else if (cancelled && run.collaboration?.exitReason !== "USER_TERMINATED") label = "已撤回";
        const status = append(footer, "span", label,
            cancelled ? "cancelled" : active(run.status) ? "active" : "bad");
        status.setAttribute("role", "status");
    }
    if (run.status === "PENDING_APPROVAL") {
        append(footer, "small", "通过后才会调用模型，审批前暂停追问");
        if (projectPath) append(footer, "a", "查看审批").href = "/#approvals";
    }
    const canStop = run.status === "RUNNING" && run.executionId && !run.stopAt;
    if ((canStop || ["PENDING_APPROVAL", "QUEUED"].includes(run.status)) && run.canManage) {
        const button = append(footer, "button", canStop ? "停止本轮" : "撤回待执行任务", "withdraw");
        button.onclick = () => endRun(run, button);
    }
    if (run.status === "INTERRUPTED" && canSend) {
        const mode = run.type === "ASK" ? run.role : run.type;
        if ([...$("mode").options].some(option => option.value === mode)) {
            const button = append(footer, "button", "在新话题续办", "resume");
            button.onclick = () => prepareDraft(run, mode);
        } else {
            append(footer, "small", "原评审方式已停用，请新建话题并选择其他方式");
        }
    }
    let stats = "本轮已记录 " + num(run.usage.total) + " token";
    if (run.unconfirmedSteps) stats += " · " + run.unconfirmedSteps + " 步用量未确认";
    if (run.runTokenLimit) {
        stats += " · 软上限 " + num(run.runTokenLimit);
        if (run.usage.total > run.runTokenLimit) stats += "（已超出 " + num(run.usage.total - run.runTokenLimit) + "）";
    }
    if (run.finishedAt) stats += " · " + ((Date.parse(run.finishedAt) - Date.parse(run.createdAt))/1000).toFixed(1) + " 秒";
    append(footer, "small", stats);
    if (run.discussion && run.status === "RUNNING" && !run.stopAt && !run.steps.some(s => s.turn.phase === "SUMMARY")) {
        if (run.discussion.summaryRequested) {
            append(footer, "small", "将在三人首轮和当前发言结束后汇总");
        } else if (canSend && config.allowReview !== false) {
            const summarize = append(footer, "button", "提前汇总", "summarize");
            summarize.title = "完成三人首轮和当前发言后停止答疑，未答问题列为待确认";
            summarize.onclick = async () => {
                summarize.disabled = true;
                try {
                    await api("/runs/" + run.runId + "/summarize", {});
                    summarize.textContent = "已请求汇总";
                } catch (e) {
                    summarize.disabled = false;
                    error(e.message);
                }
            };
        }
    }
    if (!active(run.status) || run.status === "WAITING_USER") {
        const report = append(footer, "a", "本轮报告 ↗");
        directHub.file(report, base + "/report.html");
        report.target = "_blank";
        report.rel = "noopener";
        const download = append(footer, "a", "下载本轮");
        directHub.file(download, base + "/report", "review-" + run.runId + ".md");
        download.download = "";
        const usage = append(footer, "a", "下载用量");
        directHub.file(usage, base + "/usage", "usage-" + run.runId + ".json");
        usage.download = "";
    }
    return turn;
}

// 已完成的消息在当前话题内复用，轮询只读取仍在变化的轮次。
async function refresh(version, action = "poll") {
    clearTimeout(refreshTimer);
    if (focusedRunId) return refreshFocusedRun(version, action);
    const detail = await api("/threads/" + threadId);
    if (version !== page) return;
    const runs = detail.runs;
    const waiting = runs.findIndex(r => r.status === "WAITING_USER");
    if (waiting >= visible) visible = waiting + 1;
    const recent = runs.slice(0, visible).reverse();
    const updates = await Promise.all(recent.filter(r => !completed.has(r.runId)).map(r => readRun(r.runId)));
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
    renderDecision(updates.find(run => run.status === "WAITING_USER"));
    $("history").replaceChildren(...recent.map(r => cards.get(r.runId)));
    for (const ask of $("history").querySelectorAll(".ask")) ask.hidden = $("composer").hidden;
    $("older").hidden = runs.length <= visible;
    if (action === "open") {
        const last = runs[0];
        chooseMode(last?.type === "ASK" ? last.role : last?.type || "DISCUSS");
        body.scrollTop = body.scrollHeight;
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
    $("decision").hidden = true;
    $("close").hidden = $("older").hidden = $("dialogue").hidden = $("focusedRun").hidden = true;
    const threads = await api("/threads");
    if (version !== page) return;
    const [route, anchor = "", ...extra] = location.hash.slice(1).split("/");
    if (extra.length || (anchor && (!route || route === "new"))) {
        threadId = focusedRunId = "";
        $("intro").hidden = $("draft").hidden = true;
        $("title").textContent = "无法定位任务";
        $("sessions").replaceChildren();
        $("history").replaceChildren();
        return error("请使用完整的话题和任务链接");
    }
    const next = route === "new" ? "" : route || threads[0]?.threadId || "";
    if (next !== threadId || anchor !== focusedRunId) {
        $("prompt").value = "";
        $("runTokenLimit").value = "";
        updateBudgetHint();
        resetFiles();
        completed.clear();
        visible = pageSize;
        $("history").replaceChildren();
    }
    threadId = next;
    focusedRunId = anchor;
    if (threadId) resumeDraft = null;
    $("draft").hidden = !resumeDraft;
    renderThreads(threads);
    $("sessions").replaceChildren();
    $("intro").hidden = !!threadId || !!resumeDraft;
    if (threadId) {
        $("title").textContent = "加载中…";
        if (!threads.some(t => t.threadId === threadId)) {
            $("title").textContent = "话题不存在";
            return;
        }
        await refresh(version, "open");
    } else {
        $("title").textContent = resumeDraft ? "续办中断的任务" : "新建话题";
        $("composer").hidden = $("privacy").hidden = !canSend;
        if (resumeDraft) showDraft();
        else chooseMode("DISCUSS");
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
    $("withoutFiles").checked = false;
    $("omitFiles").hidden = !resumeDraft?.attachments.length || files.length > 0;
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

$("new").onclick = () => {
    if (resumeDraft) discardDraft();
    else navigate();
};
$("sample").onclick = () => {
    $("prompt").value = "笔记列表新增「只看收藏」开关。开启时应看到所有已收藏笔记，但不能打破当前列表的搜索和归档规则。请产品、后端、QA 相互核对「所有」的边界、取消收藏后的列表行为和排序，必要时向能核实的角色提问，最后给出评审结论和可验收的场景。";
    chooseMode("DISCUSS");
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
    if (resumeDraft?.attachments.length && !files.length && !$("withoutFiles").checked) {
        $("withoutFiles").focus();
        return error("原附件未带入，请重新选择文件或确认不带附件提交。");
    }
    const payload = {threadId:threadId || null, type:teamModes[mode] ? mode : "ASK", message};
    if ($("runTokenLimit").value) {
        const limit = Number($("runTokenLimit").value);
        if (!Number.isSafeInteger(limit) || limit <= 0) return error("本轮 Token 软上限须为正整数，留空则使用 Hub 设置。");
        payload.runTokenLimit = limit;
    }
    if (payload.type === "ASK") payload.role = mode;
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
    $("discardDraft").disabled = $("withoutFiles").disabled = true;
    $("runTokenLimit").disabled = true;
    $("submit").textContent = files.length ? "解析中…" : "提交中…";
    $("submit").disabled = $("attach").disabled = $("mode").disabled = $("prompt").readOnly = true;
    try {
        const accepted = await api("/runs", data);
        if (threadId !== current) return;
        resumeDraft = null;
        resetFiles();
        $("prompt").value = "";
        $("runTokenLimit").value = "";
        updateBudgetHint();
        history.replaceState(null, "", "#" + accepted.threadId);
        await load();
        $("prompt").focus();
    } catch (e) {
        if (threadId === current) error(e.message);
    } finally {
        sending = false;
        $("discardDraft").disabled = $("withoutFiles").disabled = false;
        $("runTokenLimit").disabled = false;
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
    const value = $("mode").value;
    const mode = teamModes[value] ? config.reviewMode : config.askMode;
    $("submit").textContent = mode === "APPROVAL" ? "提交审批" : "发送";
    if (!canSend) return;
    let limit = "";
    if (value === "DISCUSS") {
        $("introText").textContent = "上传 PRD 或直接输入问题。产品、后端和 QA 会在这里交换意见、互相提问，最后由产品经理汇总评审结论。";
        limit = "首轮 3 人 · 最多 " + config.discussionReplyLimit + " 次答疑 · 1 次汇总　";
    } else if (value === "COLLAB") {
        $("introText").textContent = "产品拆解任务，后端和 QA 按依赖处理，必要时向你提问。你可以在原话题补答，最后由产品汇总。";
        limit = "只读协作 · 最多 12 个任务、16 步" + (mode === "APPROVAL" ? " · 缺少决策时本轮中断，须另开话题审批" : "") + "　";
    } else if (value === "REVIEW") {
        $("introText").textContent = "产品经理、后端工程师、QA 依次评审，每人发言一次。";
    } else {
        $("introText").textContent = "本次由" + (names[value] || value) + "单独回答，后续可在同一话题切换角色。";
    }
    $("privacy").textContent = limit + (mode === "APPROVAL" ? "审批通过后才会发送给模型 · 审批人可查看附件正文"
        : "本话题可继续引用附件正文 · 发送会调用模型并消耗额度");
}

function jumpTo(parent, run, step, label) {
    const button = append(parent, "button", label, "jump");
    button.onclick = () => $(run.runId + "-" + step.stepNo).scrollIntoView({block:"start"});
}

function renderDiscussion(parent, run) {
    const bar = append(parent, "div", undefined, "discussion");
    const progress = append(bar, "div", undefined, "line");
    const done = run.steps.filter(s => s.status === "SUCCEEDED");
    const replies = done.filter(s => s.turn.phase === "REPLY").length;
    const summary = run.steps.find(s => s.turn.phase === "SUMMARY");
    const pending = run.discussion.pendingQuestions;
    append(progress, "b", "群聊评审");
    append(progress, "small", "首轮 " + Math.min(done.length, 3) + "/3　答疑 " + replies + "/" + run.discussion.replyLimit);
    if (summary) jumpTo(progress, run, summary, run.discussion.conclusion ? "查看结论 ↓" : "查看汇总进度 ↓");
    renderMembers(bar, run);
    if (pending.length) {
        const line = append(bar, "div", undefined, "line");
        append(line, "small", summary || !active(run.status) ? "待确认" : "待回答");
        for (const no of pending) {
            const source = run.steps.find(s => s.stepNo === no);
            jumpTo(line, run, source, "#" + no + " → " + names[source.turn.question.to]);
        }
    }
}

async function init() {
    $("platformBack").hidden = !projectPath;
    config = await api("/project");
    $("runTokenLimit").placeholder = config.runTokenLimit ? num(config.runTokenLimit) : "不限";
    $("runTokenLimit").oninput = updateBudgetHint;
    updateBudgetHint();
    $("hubSettings").hidden = !config.admin;
    $("projectAudit").hidden = !config.admin;
    $("projectTasks").disabled = $("projectUsage").disabled = false;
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
    setTimeout(checkInbox, 10000);
}
init().catch(e => error(e.message));

// 飞书和自主任务也会追加消息。更新列表时保留当前话题、输入内容和待上传附件。
async function checkInbox() {
    try {
        if (document.hidden || sending) return;
        const version = page;
        const threads = await api("/threads");
        if (version !== page || JSON.stringify(threads) === JSON.stringify(listedThreads)) return;
        const previous = listedThreads.find(t => t.threadId === threadId);
        const next = threads.find(t => t.threadId === threadId);
        renderThreads(threads);
        if (next && next.updatedAt !== previous?.updatedAt) await refresh(++page);
    } catch (e) {
        error(e.message);
    } finally {
        setTimeout(checkInbox, 10000);
    }
}

function renderMembers(bar, run) {
    const members = append(bar, "div", undefined, "members");
    for (const role of ["pm", "backend", "qa"]) {
        const steps = run.steps.filter(s => s.role === role);
        const member = append(members, "div", undefined, role);
        append(member, "b", names[role]);
        if (!steps.length) {
            append(member, "small", active(run.status) ? "尚未执行" : "未执行");
            continue;
        }
        const speaking = steps.some(s => s.status === "RUNNING");
        const count = steps.filter(s => s.status === "SUCCEEDED").length;
        const missing = steps.filter(s => !["FINAL", "NOT_SENT"].includes(s.usageState)).length;
        append(member, "small", (speaking ? "发言中" : count + " 次发言") + " · "
            + num(steps.reduce((sum,s) => sum + s.usage.total, 0)) + " token"
            + (missing ? " · " + missing + " 步用量未确认" : ""));
    }
}

function renderCollaboration(parent, run, open) {
    const c = run.collaboration;
    const panel = append(parent, "div", undefined, "discussion");
    const header = append(panel, "div", undefined, "line");
    const done = c.tasks.filter(t => t.status === "SUCCEEDED").length;
    append(header, "b", "自主协作");
    append(header, "small", "完成 " + done + "/" + c.tasks.length + " 项　已用 " + run.steps.length + "/" + c.callLimit + " 步");
    const running = run.steps.filter(step => step.status === "RUNNING");
    if (running.length > 1) append(header, "small", "并行中 · " + running.map(s => names[s.role]).join("、"));
    if (run.status === "SUCCEEDED") jumpTo(header, run, run.steps.at(-1), "查看结论 ↓");
    renderMembers(panel, run);
    const taskStates = {PENDING:"等待依赖", READY:"就绪", BLOCKED:"等待协助", RUNNING:"处理中"};
    const list = append(panel, "ol", undefined, "taskList");
    for (const task of c.tasks) {
        const item = append(list, "li");
        const row = append(item, "div", undefined, "line");
        append(row, "b", task.taskId + "　" + names[task.owner]);
        if (task.parentId) append(row, "small", "来自 " + task.parentId);
        if (task.dependsOn.length) append(row, "small", "依赖 " + task.dependsOn.join("、"));
        append(row, "span", taskStates[task.status] || states[task.status], "state " + task.status);
        const step = run.steps.find(s => s.stepNo === task.outputStep);
        if (step) jumpTo(row, run, step, "产出 #" + step.stepNo);
        append(item, "p", task.goal);
        const result = c.events.find(e => e.taskId === task.taskId && e.type === "COMPLETE");
        if (result) {
            const view = append(item, "details");
            view.dataset.id = run.runId + "-" + task.taskId;
            view.open = open.has(view.dataset.id);
            append(view, "summary", "查看任务结论");
            append(view, "p", result.payload);
        }
    }
    if (c.exitReason && run.status !== "SUCCEEDED") append(panel, "p", c.summary || c.exitReason, "request");
    if (!c.events.length) return;
    const log = append(panel, "details");
    log.dataset.id = run.runId + "-events";
    log.open = open.has(log.dataset.id);
    append(log, "summary", "任务流转 · " + c.events.length + " 条");
    for (const event of c.events) {
        const context = [event.stepNo && "#" + event.stepNo, event.taskId, names[event.actor] || event.actor].filter(Boolean);
        append(log, "p", time(event.at) + "　" + context.join(" · ") + "　" + event.type + "　" + (event.payload || ""));
    }
}

// 表单独立于轮询刷新的历史区，只有待答问题变化时才清空输入。
function renderDecision(run) {
    const form = $("decision");
    const unanswered = run?.collaboration?.questions.filter(q => q.status === "OPEN") || [];
    const question = unanswered[0];
    form.hidden = !question;
    if (!question) return;
    const key = run.runId + "/" + question.questionId;
    if (form.dataset.question === key) return;
    form.dataset.question = key;
    const approved = run.collaboration.approvalRequired || config.reviewMode === "APPROVAL";
    const own = run.collaboration.submittedBy === config.account;
    const canAnswer = own && config.canSubmit && config.allowReview && !approved;
    $("decisionHeading").textContent = (canAnswer ? "需要你确认" : "待补答") + " · " + question.taskId
        + (unanswered.length > 1 ? " · 还有 " + unanswered.length + " 个问题" : "");
    $("decisionText").textContent = question.question;
    $("decisionAnswer").value = "";
    $("decisionAnswer").hidden = $("resumeCollab").hidden = !canAnswer;
    $("stopCollab").hidden = !run.canManage;
    $("decisionHint").textContent = approved ? "有审批要求，须终止后另开话题提交完整需求。"
        : canAnswer ? "Pi 已释放。全部问题答复后继续本轮任务，调用模型会消耗额度。" : "等待提交人处理。";
    $("resumeCollab").textContent = unanswered.length > 1 ? "保存并回答下一题" : "补答并继续";
    const submit = async stop => {
        const answer = $("decisionAnswer").value.trim();
        if (!stop && !canAnswer) return;
        if (!stop && !answer) return error("请先填写补充决策。");
        if (stop && !confirm("终止后保留已完成的步骤和用量，停用本轮用过的角色会话。本轮无法继续，确定终止？")) return;
        const base = "/runs/" + run.runId + "/collab/";
        const version = page;
        $("resumeCollab").disabled = $("stopCollab").disabled = true;
        error();
        try {
            if (stop) await api(base + "terminate", {questionId:question.questionId});
            else await api(base + "questions/" + encodeURIComponent(question.questionId) + "/answer", {answer});
            if (version === page) await refresh(++page);
        } catch (e) {
            if (threadId === run.threadId) error(e.message);
        } finally {
            $("resumeCollab").disabled = $("stopCollab").disabled = false;
        }
    };
    form.onsubmit = event => {
        event.preventDefault();
        submit(false);
    };
    $("stopCollab").onclick = () => submit(true);
}

async function endRun(run, button) {
    const running = run.status === "RUNNING";
    let notice = "撤回当前任务？本轮不会启动模型，已提交的内容和附件仍可查阅。";
    if (running) {
        notice = "停止本轮？已开始的步骤仍会消耗 Token 直到收尾，之后不会启动新步骤。发言和用量会保留，本轮无法恢复。";
    } else if (run.steps.length) {
        notice = "撤回当前任务？已完成的步骤、补答和用量仍可查阅。本轮不会继续执行，用过的角色会话将停用。";
    }
    if (!confirm(notice)) return;
    button.disabled = true;
    error();
    try {
        const url = "/runs/" + run.runId;
        if (running) await api(url + "/stop", {executionId:run.executionId});
        else await api(url + "/cancel", {expectedStatus:run.status, expectedVersion:run.collaboration?.stateVersion});
    } catch (e) {
        if (threadId !== run.threadId) return;
        if (e.status !== 409) {
            button.disabled = false;
            return error(e.message);
        }
        error("任务状态已变化，操作未生效。请核对最新状态。");
    }
    if (threadId === run.threadId) await refresh(++page).catch(e => error(e.message));
}

// 续办只在当前页面保存一份可编辑草稿。不复用旧话题、附件或提交编号。
function prepareDraft(run, mode) {
    if (sending) return;
    const unsent = files.length || $("prompt").value.trim() || $("decisionAnswer").value.trim() || $("runTokenLimit").value;
    const text = "在新话题中复制这条需求？原记录保留，附件需重新选择。只有再次发送才会提交。";
    if (!confirm(text + (unsent ? "\n当前未发送的输入将被清空。" : ""))) return;
    resumeDraft = {runId:run.runId, threadId:run.threadId, message:run.message, mode, attachments:run.attachments};
    $("decisionAnswer").value = "";
    navigate();
}

function showDraft() {
    $("draftSource").href = "#" + resumeDraft.threadId + "/" + resumeDraft.runId;
    $("draftId").textContent = "原任务 " + resumeDraft.runId;
    $("draftFiles").replaceChildren();
    for (const file of resumeDraft.attachments) append($("draftFiles"), "li", "未带入 · " + file.name);
    $("withoutFiles").checked = false;
    $("omitFiles").hidden = !resumeDraft.attachments.length;
    $("prompt").value = resumeDraft.message;
    chooseMode(resumeDraft.mode);
}

function discardDraft() {
    if (sending || !confirm("清空这份未提交的草稿及已选附件？原任务不受影响。")) return;
    resumeDraft = null;
    resetFiles();
    $("prompt").value = "";
    $("runTokenLimit").value = "";
    updateBudgetHint();
    navigate();
}

$("discardDraft").onclick = discardDraft;

function updateBudgetHint() {
    const field = $("runTokenLimit");
    const hint = $("budgetHint");
    hint.hidden = !config.runTokenLimit && !field.value;
    const ceiling = config.runTokenLimit ? "Hub 上限 " + num(config.runTokenLimit) + "，取较小值。" : "留空不限。";
    hint.textContent = ceiling + "每步开始前检查，单步可能超额。下一轮恢复 Hub 设置。";
    field.title = hint.textContent;
}

// 带轮次的链接只加载目标任务，不能用其他轮次的操作区代替。
async function refreshFocusedRun(version, action) {
    const thread = listedThreads.find(item => item.threadId === threadId);
    const missing = "该轮不存在或不属于此话题";
    let run;
    try {
        run = await readRun(focusedRunId, "?threadId=" + encodeURIComponent(threadId));
    } catch (e) {
        if (version !== page) return;
        if (e.status !== 404) throw e;
    }
    if (version !== page) return;
    if (!thread || !run || run.threadId !== threadId || run.runId !== focusedRunId) {
        $("title").textContent = "无法定位任务";
        $("history").replaceChildren();
        $("decision").hidden = $("focusedRun").hidden = true;
        return error(missing);
    }
    $("title").textContent = shortTitle(thread.title) + (thread.closed ? " · 已关闭" : "");
    $("focusedId").textContent = states[run.status] + " · 仅查看任务 " + run.runId;
    $("wholeThread").href = "#" + threadId;
    $("focusedRun").hidden = false;
    const open = new Set([...$("history").querySelectorAll("details[open]")].map(node => node.dataset.id));
    const top = $("body").scrollTop;
    $("history").replaceChildren(renderRun(run, open));
    renderDecision(run.status === "WAITING_USER" ? run : null);
    $("body").scrollTop = action === "open" ? 0 : top;
    if (active(run.status)) {
        refreshTimer = setTimeout(() => refresh(version).catch(e => error(e.message)), 2000);
    }
}

async function readRun(id, query = "") {
    const path = "/runs/" + encodeURIComponent(id);
    const run = await api(path + query);
    if (active(run.status)) {
        run.canManage = config.admin || (config.canSubmit && await api(path + "/can-manage"));
    }
    return run;
}
