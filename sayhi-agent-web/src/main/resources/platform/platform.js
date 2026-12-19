"use strict";

const $ = id => document.getElementById(id);
const titles = {overview:"运行总览", projects:"项目与角色", threads:"会话记录", tasks:"任务列表",
    approvals:"任务审批", usage:"Token 与成本", prices:"模型单价"};
const roleNames = {pm:"产品经理", backend:"后端工程师", qa:"QA 工程师"};
const accounts = {ADMIN:"管理员", MEMBER:"项目成员", REVIEWER:"审批人", VIEWER:"只读用户"};
const modes = {OPEN:"直接执行", APPROVAL:"审批后执行", DISABLED:"停用"};
const states = {PENDING_APPROVAL:"待审批", QUEUED:"排队中", RUNNING:"执行中", SUCCEEDED:"已完成",
    FAILED:"失败", INTERRUPTED:"已中断", REJECTED:"已驳回", WAITING_USER:"等待确认", CANCELLED:"已终止"};
const tones = {PENDING_APPROVAL:"warn", WAITING_USER:"warn", QUEUED:"live", RUNNING:"live", SUCCEEDED:"good", FAILED:"bad", REJECTED:"bad"};
const number = value => value.toLocaleString("zh-CN");
const money = value => value == null ? "未定价" : value === 0 ? "$0" : value < 0.000001 ? "< $0.000001"
    : "$" + value.toLocaleString("en-US", {minimumFractionDigits:2, maximumFractionDigits:6});
const time = value => new Date(value).toLocaleString("zh-CN", {timeZone:"Asia/Shanghai", hour12:false});
const roleName = code => roleNames[code] || code;
const taskName = task => ({DISCUSS:"群聊评审", REVIEW:"顺序评审", COLLAB:"自主协作"})[task.type] || roleName(task.role);
const prefix = "/api/platform";
const projectPath = p => "/projects/" + encodeURIComponent(p.key);
const projectApi = p => projectPath(p) + "/api/v1";
const admin = () => user?.role === "ADMIN";
const active = status => ["PENDING_APPROVAL", "QUEUED", "RUNNING", "WAITING_USER"].includes(status);
let user, page = "overview", projects = [], prices = [], revision = 0, timer;
let selectedProject, selectedTask, roleFields = [];

function element(parent, tag, text, style) {
    const node = document.createElement(tag);
    if (style) node.className = style;
    if (text != null) node.textContent = text;
    parent.append(node);
    return node;
}

function link(parent, text, href, style) {
    const a = element(parent, "a", text, style);
    a.href = href;
    return a;
}

function action(parent, label, handler, style = "link") {
    const button = element(parent, "button", label, style);
    button.type = "button";
    button.onclick = handler;
    return button;
}

function tag(parent, text, tone = "") {
    return element(parent, "span", text, "tag " + tone);
}

function error(message = "") {
    $("error").hidden = !message;
    $("error").textContent = message;
}

function requireLogin() {
    directHub.clear();
    clearTimeout(timer);
    user = null;
    projects = [];
    prices = [];
    $("content").replaceChildren();
    $("metrics").hidden = $("filters").hidden = $("empty").hidden = true;
    for (const dialog of document.querySelectorAll("dialog[open]")) dialog.close();
    $("loginForm").reset();
    $("login").showModal();
}

async function api(path, method = "GET", data) {
    const options = {method};
    if (data !== undefined) {
        options.headers = {"Content-Type":"application/json"};
        options.body = JSON.stringify(data);
    }
    const response = await directHub.request(path, options);
    if (response.status === 204) return;
    if (response.status === 401 && path !== prefix + "/login") {
        requireLogin();
        throw new Error("请登录平台");
    }
    const body = await response.json();
    if (!response.ok) throw new Error(body.detail || body.message || "操作失败，请检查平台与 Hub");
    return body;
}

function navigate() {
    const tab = location.hash.slice(1);
    page = Object.hasOwn(titles, tab) && (tab !== "prices" || admin()) ? tab : "overview";
    for (const a of document.querySelectorAll("nav a")) {
        if (a.hash === "#" + page) a.setAttribute("aria-current", "page");
        else a.removeAttribute("aria-current");
    }
    document.title = titles[page] + " · SayHi AI";
    $("title").textContent = titles[page];
    $("search").value = $("status").value = "";
    $("scope").hidden = page === "prices";
    $("content").replaceChildren();
    $("metrics").hidden = $("filters").hidden = $("empty").hidden = true;
    window.scrollTo(0, 0);
    refresh();
}

async function loadProject(project) {
    try {
        const data = await api(prefix + projectPath(project) + "/overview");
        const result = {...project, ...data};
        if (page === "threads") result.threads = await api(projectApi(project) + "/threads");
        if (["overview", "tasks", "approvals"].includes(page)) {
            const visible = result.hub.tasks.filter(task => page !== "approvals" || task.status === "PENDING_APPROVAL");
            for (let i = 0; i < visible.length; i += 200) {
                const batch = visible.slice(i, i + 200);
                const labels = await api(projectApi(project) + "/runs/titles", "POST", batch.map(t => t.runId));
                for (const task of batch) task.title = labels[task.runId] || task.title;
            }
        }
        return result;
    } catch (e) {
        return {...project, error:e.message};
    }
}

async function refresh() {
    clearTimeout(timer);
    if (!user) return;
    const current = ++revision;
    $("reload").disabled = true;
    try {
        const list = await api(prefix + "/projects");
        const [data, rates] = await Promise.all([
            Promise.all(list.map(loadProject)), admin() ? api(prefix + "/prices") : Promise.resolve([])
        ]);
        if (!user || current !== revision) return;
        projects = data;
        prices = rates;
        const preferred = $("scope").value;
        $("scope").replaceChildren(new Option("全部项目", ""));
        for (const p of projects) $("scope").add(new Option(p.name + " · " + p.key, p.key));
        if (projects.some(p => p.key === preferred)) $("scope").value = preferred;
        $("subtitle").textContent = "更新于 " + time(Date.now()) + "　·　" + projects.filter(p => p.hub).length
            + " / " + projects.length + " 个 Hub 在线";
        error();
        render();
    } catch (e) {
        if (current === revision && user) error(e.message);
    } finally {
        if (current === revision) {
            $("reload").disabled = false;
            if (user) schedule();
        }
    }
}

function schedule() {
    clearTimeout(timer);
    const busy = projects.some(p => p.hub?.tasks.some(t => active(t.status)));
    timer = setTimeout(() => {
        if (!user) return;
        if (document.hidden || document.querySelector("dialog[open]")) schedule();
        else refresh();
    }, busy ? 5000 : 30000);
}

function panel(title, columns, items, renderRow, emptyText) {
    const box = element($("content"), "section", null, "panel");
    const heading = element(box, "div", null, "sectionHead");
    element(heading, "h2", title);
    const table = element(element(box, "div", null, "scroll"), "table");
    const header = element(element(table, "thead"), "tr");
    for (const column of columns) element(header, "th", column);
    const body = element(table, "tbody");
    for (const item of items) {
        const row = element(body, "tr");
        renderRow(columns.map(() => element(row, "td")), item);
    }
    if (!items.length) element(element(body,"tr"),"td",emptyText,"emptyRow").colSpan = columns.length;
    return {box, heading};
}

function metric(name, value, detail) {
    const card = element($("metrics"), "div", null, "metric");
    element(card, "span", name, "muted");
    element(card, "b", value, "number");
    element(card, "small", detail);
}

function metrics(list) {
    const online = list.filter(p => p.hub);
    const sum = fn => online.reduce((value, p) => value + fn(p), 0);
    const pending = sum(p => p.hub.counts.PENDING_APPROVAL || 0);
    const running = sum(p => (p.hub.counts.QUEUED || 0) + (p.hub.counts.RUNNING || 0));
    const tokens = sum(p => p.bill.tokens);
    const unknown = sum(p => p.bill.unpricedTokens);
    const unconfirmed = sum(p => p.bill.unconfirmedSteps);
    const cost = sum(p => p.bill.cost);
    $("metrics").replaceChildren();
    metric("在线项目", online.length + " / " + list.length, "离线项目未计入汇总");
    metric("待审批", online.length ? number(pending) : "—", number(running) + " 个任务排队或执行中");
    metric("已记录 Token", online.length ? number(tokens) : "—",
        unconfirmed ? number(unconfirmed) + " 步用量未确认" : "含输入、输出与缓存读写");
    metric("已定价部分估算", !online.length ? "—" : tokens && tokens === unknown ? "未定价" : money(cost),
        unknown ? number(unknown) + " Token 未定价" : "按当前模型单价估算 · USD");
}

function label(cell, title, note) {
    const line = element(cell, "span", title, "title");
    line.title = title;
    if (note) element(cell, "small", note).title = note;
}

function renderProjects(list) {
    const {heading} = panel("项目与角色", ["项目 / 环境", "Hub", "可用角色", "问答 / 评审", "累计 Token", "操作"], list,
        ([name, status, roles, flow, usage, actions], p) => {
            label(name, p.name, p.key);
            const mismatch = p.hub && p.agentSha && p.agentSha !== p.hub.info.agentSha;
            if (!p.hub) tag(status, "离线", "bad");
            else if (!p.enabled) tag(status, "已暂停", "warn");
            else if (mismatch) tag(status, "版本待确认", "warn");
            else tag(status, "在线", "good");
            element(status, "small", p.error || "127.0.0.1:" + p.port).title = p.error || "";
            const enabled = Object.keys(p.roles).filter(role => p.roles[role].enabled);
            element(roles, "span", enabled.map(roleName).join(" · ") || "已全部停用", "roleNames");
            if (p.hub) element(roles, "small", "Pi " + p.hub.info.piVersion + " · 角色 " + p.hub.info.agentSha.slice(0,8));
            const canReview = ["pm","backend","qa"].every(role => enabled.includes(role));
            flow.textContent = modes[p.askMode] + " / " + (canReview ? modes[p.reviewMode] : "角色停用");
            if (p.bill) {
                element(usage, "span", number(p.bill.tokens), "number");
                if (p.bill.unconfirmedSteps) element(usage, "small", number(p.bill.unconfirmedSteps) + " 步用量未确认");
                if (p.tokenLimit) element(usage, "small", (p.bill.tokens >= p.tokenLimit ? "已达上限 " : "上限 ") + number(p.tokenLimit));
            } else usage.textContent = "—";
            const row = element(actions, "div", null, "row");
            if (p.hub) link(row, "进入会话", projectPath(p));
            if (admin()) action(row, "设置", () => openSettings(p));
        }, "没有匹配的项目");
    if (page === "overview") link(heading, "管理项目 →", "#projects");
}

function matches(...fields) {
    const query = $("search").value.trim().toLowerCase();
    return fields.some(value => String(value || "").toLowerCase().includes(query));
}

function renderTasks(list) {
    const approvals = page === "approvals";
    let tasks = list.flatMap(p => (p.hub?.tasks || []).map(task => ({p, task})));
    tasks = tasks.filter(({p,task:t}) => (!approvals || t.status === "PENDING_APPROVAL")
        && (!$("status").value || t.status === $("status").value)
        && matches(p.name,p.key,t.title,t.runId,t.threadId,t.submittedBy)).sort((a,b) => b.task.createdAt.localeCompare(a.task.createdAt));
    if (page === "overview") tasks = tasks.slice(0, 8);
    const {box, heading} = panel(approvals ? "待审批任务" : "最近任务",
        ["需求 / 问题", "项目", "状态", "发起人", "用量", "操作"], tasks,
        ([title,project,status,userCell,usage,actions], {p,task:t}) => {
            action(title, t.title || t.runId, () => openTask(p,t), "link title").title = t.title;
            element(title, "small", time(t.createdAt));
            label(project, p.name, taskName(t));
            tag(status, states[t.status], tones[t.status]);
            userCell.textContent = t.submittedBy || "本机";
            usage.textContent = number(t.tokens);
            if (t.unconfirmedSteps) element(usage, "small", number(t.unconfirmedSteps) + " 步用量未确认");
            if (t.runTokenLimit) element(usage, "small", "本轮软上限 " + number(t.runTokenLimit));
            const row = element(actions, "div", null, "row");
            action(row, t.status === "PENDING_APPROVAL" && (admin() || user.role === "REVIEWER") ? "审批" : "详情",
                () => openTask(p,t));
            link(row, "会话", projectPath(p) + "#" + t.threadId + "/" + t.runId);
        }, approvals ? "暂无待审批的任务" : "还没有匹配的任务");
    if (page === "overview") link(heading, "全部任务 →", "#tasks");
    if (page === "tasks") element(box,"p","每个在线项目展示全部未结束任务和最近 50 个已结束任务，更早的记录可在会话中查看。","caption");
}

function renderThreads(list) {
    const rows = list.flatMap(p => (p.threads || []).map(t => ({p,t})))
        .filter(({p,t}) => matches(p.name,p.key,t.title,t.threadId))
        .sort((a,b) => b.t.updatedAt.localeCompare(a.t.updatedAt));
    panel("项目会话", ["话题", "所属项目", "状态", "最近提交", "操作"], rows,
        ([title,project,status,updated,actions], {p,t}) => {
            link(title, t.title, projectPath(p) + "#" + t.threadId, "title").title = t.title;
            element(title,"small",t.threadId);
            label(project,p.name,p.key);
            tag(status,t.closed ? "已关闭" : "开放中",t.closed ? "" : "good");
            updated.textContent = time(t.updatedAt);
            const row = element(actions,"div",null,"row");
            link(row, "查看", projectPath(p) + "#" + t.threadId);
            const download = link(row, "下载对话", "#");
            directHub.file(download, projectApi(p) + "/threads/" + t.threadId + "/dialogue", "conversation-" + t.threadId + ".md");
            download.download = "";
        }, "暂无匹配的会话");
}

function renderUsage(list) {
    const rows = list.flatMap(p => (p.bill?.charges || []).map(charge => ({p,charge})));
    const {box,heading} = panel("按项目、角色与实际模型统计",
        ["项目 / 角色", "实际模型", "步骤", "输入", "输出", "缓存读", "缓存写", "Token 合计", "费用估算"], rows,
        ([project,model,steps,input,output,read,write,total,cost], {p,charge:c}) => {
            label(project,p.name,roleName(c.role));
            model.textContent = c.modelId || "尚未记录";
            steps.textContent = number(c.steps);
            if (c.unconfirmedSteps) element(steps, "small", number(c.unconfirmedSteps) + " 步用量未确认");
            input.textContent = number(c.tokens.input);
            output.textContent = number(c.tokens.output);
            read.textContent = number(c.tokens.cacheRead);
            write.textContent = number(c.tokens.cacheWrite);
            total.textContent = number(c.tokens.total);
            if (c.cost == null && admin() && c.modelId) action(cost,"填写单价",() => openPrice({modelId:c.modelId}));
            else cost.textContent = money(c.cost);
        }, "尚无用量记录");
    if (admin()) link(heading, "管理单价 →", "#prices");
    element(box,"p","按步骤增量统计，含缓存读写。未确认步骤只计已记录值，费用可能不完整。未定价模型的费用留空。","caption");
}

function renderPrices() {
    const {heading} = panel("每百万 Token 单价 · USD", ["模型", "输入", "输出", "缓存读取", "缓存写入", "操作"], prices,
        ([model,input,output,read,write,actions], rate) => {
            model.textContent = rate.modelId;
            input.textContent = rate.input;
            output.textContent = rate.output;
            read.textContent = rate.cacheRead;
            write.textContent = rate.cacheWrite;
            action(actions, "编辑", () => openPrice(rate));
        }, "尚未设置价格。可按用量页中的实际模型标识新增单价。");
    action(heading,"＋ 新增单价",() => openPrice({}),"primary");
}

function render() {
    const list = projects.filter(p => !$("scope").value || p.key === $("scope").value);
    const pending = projects.reduce((sum,p) => sum + (p.hub?.counts.PENDING_APPROVAL || 0),0);
    $("badge").textContent = pending;
    $("badge").hidden = !pending;
    $("empty").hidden = projects.length > 0 || page === "prices";
    $("filters").hidden = !projects.length || !["tasks","approvals","threads"].includes(page);
    $("status").hidden = page !== "tasks";
    $("metrics").hidden = !projects.length || !["overview","usage"].includes(page);
    $("content").replaceChildren();
    if (!$("empty").hidden) return;
    if (!$("metrics").hidden) metrics(list);
    if (page !== "prices" && list.some(p => p.error)) {
        element($("content"),"p","部分项目无法读取，汇总中已排除 "
            + list.filter(p => p.error).map(p => p.name + "（" + p.error + "）").join("、"),"warning");
    }
    if (["overview","projects"].includes(page)) renderProjects(list);
    if (["overview","tasks","approvals"].includes(page)) renderTasks(list);
    if (page === "threads") renderThreads(list);
    if (page === "usage") renderUsage(list);
    if (page === "prices" && admin()) renderPrices();
}

function showDialog(id) {
    const dialog = $(id);
    dialog.querySelector(".formError").textContent = "";
    dialog.showModal();
}

function openSettings(project) {
    selectedProject = project;
    const info = project.hub?.info;
    const form = $("settingsForm").elements;
    $("settingsTitle").textContent = project.name + " · 项目设置";
    $("identity").textContent = project.key + (info ? "　代码 " + info.codeSha.slice(0,12) + "　Pi " + info.piVersion
        : "　Hub 离线，可修改端口后重新连接");
    $("endpoint").value = location.origin + projectPath(project);
    form.displayName.value = project.name;
    form.port.value = project.port;
    form.enabled.checked = project.enabled;
    form.askMode.value = project.askMode;
    form.reviewMode.value = project.reviewMode;
    form.tokenLimit.value = project.tokenLimit;
    form.pin.checked = !!project.agentSha;
    form.pin.disabled = !info;
    const changed = info && project.agentSha && project.agentSha !== info.agentSha;
    $("revision").textContent = info ? "当前角色资料 " + info.agentSha.slice(0,12)
        + (changed ? "，原批准版本 " + project.agentSha.slice(0,12) + "。保存并勾选下方选项将批准当前版本。" : "")
        : "重新连接后可查看角色资料和可选模型。";
    $("rules").replaceChildren();
    roleFields = [];
    const roles = info?.roles || Object.keys(project.roles).map(name => ({name}));
    for (const role of roles) {
        const rule = project.roles[role.name] || {enabled:false, model:""};
        const row = element($("rules"), "div", null, "rule");
        const cell = element(row, "div");
        const label = element(cell, "label", null, "check");
        const checkbox = element(label, "input");
        checkbox.type = "checkbox";
        checkbox.checked = rule.enabled;
        label.append(roleName(role.name));
        if (role.directory) element(cell, "small", "agents/" + role.directory + "/AGENTS.md");
        const model = element(row, "select");
        model.setAttribute("aria-label", roleName(role.name) + "的模型");
        model.add(new Option("沿用 " + (role.model || "Pi 默认模型"), ""));
        const available = new Set(info?.allowedModels || []);
        for (const id of available) model.add(new Option(id,id));
        if (rule.model && !available.has(rule.model)) model.add(new Option(rule.model + " · 待核对", rule.model));
        model.value = rule.model;
        roleFields.push({name:role.name,checkbox,model});
    }
    showDialog("settings");
}

function openPrice(rate) {
    const form = $("priceForm");
    form.reset();
    const models = new Set();
    for (const p of projects) {
        for (const model of p.hub?.info.allowedModels || []) models.add(model);
        for (const c of p.bill?.charges || []) if (c.modelId) models.add(c.modelId);
    }
    $("knownModels").replaceChildren(...[...models].map(id => new Option(id,id)));
    for (const field of ["modelId","input","output","cacheRead","cacheWrite"]) {
        form.elements[field].value = rate[field] ?? "";
    }
    form.elements.modelId.readOnly = !!rate.modelId;
    showDialog("price");
}

async function openTask(project, task) {
    selectedProject = project;
    selectedTask = task;
    const body = $("detailBody");
    $("decisionFields").hidden = true;
    $("decisionForm").reset();
    $("detailTitle").textContent = task.status === "PENDING_APPROVAL" ? "待审批任务" : "任务详情";
    body.textContent = "正在读取任务…";
    showDialog("detail");
    try {
        const base = projectApi(project) + "/runs/" + task.runId;
        const run = await api(base);
        if (selectedTask !== task || !$("detail").open) return;
        body.replaceChildren();
        const header = element(body,"div",null,"row");
        tag(header,states[run.status],tones[run.status]);
        element(header,"b",project.name + " · " + taskName(run));
        element(body,"p",(task.submittedBy || "本机") + " 发起　" + time(run.createdAt),"muted");
        element(body,"code",run.runId);
        element(body,"h3","原始消息");
        element(body,"pre",run.message);
        for (const file of run.attachments) {
            const attachment = link(element(body,"div",null,"row"),file.name + " · 查看正文 ↗","#");
            directHub.file(attachment, base + "/attachments/" + file.fileNo);
            attachment.target = "_blank";
            attachment.rel = "noopener";
        }
        element(body,"h3","执行范围");
        element(body,"p",run.projectId + " · " + run.environment + "　代码 " + run.codeSha.slice(0,12)
            + "　角色 " + run.agentSha.slice(0,12) + "　Pi " + run.piVersion,"muted");
        if (run.discussion) {
            element(body,"p","3 人首轮发言 · 最多 " + run.discussion.replyLimit + " 次答疑 · 产品经理汇总");
        }
        if (run.collaboration) {
            const c = run.collaboration;
            element(body,"p","自主协作 · 任务 " + c.tasks.length + "/" + c.taskLimit + " · 步数 " + c.piCalls + "/" + c.callLimit);
            if (run.status === "WAITING_USER") element(body,"p","请原提交人打开话题补答或终止本轮。","warning");
            if (run.status === "PENDING_APPROVAL") element(body,"p","本次授权仅含当前需求，后续补充决策需要重新提交审批。","muted");
        }
        const roles = run.type === "ASK" ? [run.role] : ["pm","backend","qa"];
        for (const role of roles) {
            const steps = run.steps.filter(s => s.role === role);
            const step = steps.at(-1);
            const model = step?.model ? step.provider + "/" + step.model
                : task.models[role] || project.hub.info.roles.find(r => r.name === role)?.model || "Pi 默认模型";
            const tokens = steps.reduce((sum, s) => sum + s.usage.total, 0);
            const missing = steps.filter(s => !["NOT_SENT","FINAL"].includes(s.usageState)).length;
            const note = missing ? " · " + missing + " 步用量未确认" : "";
            element(body,"p",roleName(role) + " · " + model + (step ? " · " + steps.length + " 步 · " + number(tokens) + " Token" + note : " · 未执行"));
        }
        if (run.discussion?.conclusion) {
            element(body,"h3","评审结论");
            element(body,"pre",run.discussion.conclusion);
        }
        if (run.collaboration?.summary) {
            element(body,"h3",run.status === "SUCCEEDED" ? "协作结论" : "部分结果");
            element(body,"pre",run.collaboration.summary);
        }
        if (run.discussion?.pendingQuestions.length) {
            element(body,"h3",active(run.status) ? "待回答" : "待确认");
            for (const no of run.discussion.pendingQuestions) {
                const source = run.steps.find(s => s.stepNo === no);
                const question = source.turn.question;
                element(body,"pre","#" + no + " " + roleName(source.role) + " → " + roleName(question.to) + "　" + question.text);
            }
        }
        if (task.decidedBy) {
            element(body,"h3",run.status === "REJECTED" ? "已驳回" : "审批已通过");
            element(body,"p",task.decidedBy + " · " + time(task.decidedAt),"muted");
            if (task.note) element(body,"p",task.note);
        }
        if (run.runTokenLimit) element(body,"p","本轮软上限 " + number(run.runTokenLimit) + " Token，每步开始前检查");
        if (run.error && run.error !== task.note) element(body,"p",run.error === "RUN_TOKEN_LIMIT_REACHED"
            ? "本轮用量已达软上限，未启动后续步骤。" : run.error,"warning");
        const row = element(body,"div",null,"row");
        link(row,"打开原话题 →",projectPath(project) + "#" + task.threadId + "/" + task.runId);
        if (!active(run.status) || run.status === "WAITING_USER") {
            const report = link(row,"查看报告 ↗","#");
            directHub.file(report, base + "/report.html");
            report.target = "_blank";
            report.rel = "noopener";
        }
        $("decisionFields").hidden = run.status !== "PENDING_APPROVAL" || !(admin() || user.role === "REVIEWER");
    } catch (e) {
        body.textContent = e.message;
    }
}

function submitForm(id, handle) {
    $(id).onsubmit = async event => {
        event.preventDefault();
        const form = $(id);
        const dialog = form.closest("dialog");
        const message = form.querySelector(".formError");
        message.textContent = "";
        const buttons = [...form.querySelectorAll("button")];
        buttons.forEach(button => button.disabled = true);
        try {
            await handle(form.elements, event.submitter?.value);
            dialog.close();
            if (id === "loginForm") start();
            else await refresh();
        } catch (e) {
            message.textContent = e.message;
        } finally {
            buttons.forEach(button => button.disabled = false);
        }
    };
}

submitForm("connectForm", async form => {
    await api(prefix + "/projects","POST",{port:Number(form.port.value),name:form.displayName.value.trim()});
    $("scope").value = "";
    if (page !== "projects" && page !== "overview") location.hash = "projects";
});

submitForm("settingsForm", async form => {
    const p = selectedProject;
    const roles = Object.fromEntries(roleFields.map(({name,checkbox,model}) =>
        [name,{enabled:checkbox.checked,model:model.value}]));
    const agentSha = form.pin.checked ? p.hub?.info.agentSha || p.agentSha : "";
    await api(prefix + projectPath(p),"PUT",{
        key:p.key, name:form.displayName.value.trim(), port:Number(form.port.value), enabled:form.enabled.checked,
        askMode:form.askMode.value, reviewMode:form.reviewMode.value, tokenLimit:Number(form.tokenLimit.value),
        agentSha, roles
    });
});

submitForm("priceForm", async form => {
    const rate = {modelId:form.modelId.value.trim()};
    for (const key of ["input","output","cacheRead","cacheWrite"]) rate[key] = Number(form[key].value);
    await api(prefix + "/prices","PUT",rate);
});

submitForm("decisionForm", async (form,choice) => {
    if (!["approve","reject"].includes(choice)) throw new Error("请选择审批结果");
    const note = form.note.value.trim();
    if (choice === "reject" && !note) throw new Error("请说明驳回原因");
    await api(projectApi(selectedProject) + "/runs/" + selectedTask.runId + "/decision","POST",{
        approve:choice === "approve",note
    });
});

submitForm("loginForm", async form => {
    user = await api(prefix + "/login","POST",{token:form.token.value});
    form.token.value = "";
});

function start() {
    $("user").textContent = user.local ? "本机使用" : user.name;
    $("userRole").textContent = accounts[user.role];
    $("logout").hidden = user.local;
    for (const node of document.querySelectorAll("[data-admin]")) node.hidden = !admin();
    if (!admin()) {
        $("emptyTitle").textContent = "暂无可访问的项目";
        $("emptyHint").textContent = "请联系管理员为当前账号分配项目。";
    } else {
        $("emptyTitle").textContent = "接入第一个项目";
        $("emptyHint").textContent = "托管 Hub 启动后会自动登记。首次使用可运行 ./start-platform.command --with-hub，稍后刷新。";
    }
    navigate();
}

for (const [value,label] of Object.entries(states)) $("status").add(new Option(label,value));
for (const field of ["askMode","reviewMode"]) {
    for (const [value,label] of Object.entries(modes)) $("settingsForm").elements[field].add(new Option(label,value));
}
for (const button of document.querySelectorAll("[data-close]")) {
    button.onclick = () => button.closest("dialog").close();
}
$("login").oncancel = event => event.preventDefault();
$("first").onclick = $("register").onclick = () => {
    $("connectForm").reset();
    showDialog("connect");
};
$("logout").onclick = async () => {
    try {
        await api(prefix + "/logout", "POST");
        location.replace("/");
    } catch (e) { error(e.message); }
};
$("scope").onchange = $("status").onchange = $("search").oninput = render;
$("reload").onclick = refresh;
$("endpoint").onclick = event => event.target.select();
$("detach").onclick = async () => {
    const project = selectedProject;
    if (!confirm("解除 " + project.name + " 的登记并移除平台策略？原 Hub、任务和会话会保留。待审批任务需重新接入后处理。")) return;
    $("detach").disabled = true;
    try {
        await api(prefix + projectPath(project), "DELETE");
        $("settings").close();
        await refresh();
    } catch (e) {
        $("settingsForm").querySelector(".formError").textContent = e.message;
    } finally {
        $("detach").disabled = false;
    }
};
window.addEventListener("hashchange",() => { if (user) navigate(); });

async function init() {
    try {
        user = await api(prefix + "/me");
        start();
    } catch (e) {
        if (!$("login").open) error(e.message);
    }
}
init();
