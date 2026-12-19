"use strict";

// 工作台复用项目页的直连凭据。只有用户动作发 POST，切换任务和轮询只读。
(() => {
    const desk = $("developmentDesk"), confirmBox = $("devConfirmation");
    const tabs = [...desk.querySelectorAll("[data-view]")];
    const heading = $("devOverview"), content = $("devContent");
    const endpoint = "/development";
    const labels = {
        DISCUSSION:"角色讨论", ADOPT:"核对源码", KUN:"Kun 设计", CLAUDE:"Claude Code 复核",
        IMPLEMENT:"Claude Code 实施", REVIEW:"整理候选", CRITIQUE:"复核补丁", PENDING:"待代码审批",
        APPROVE:"编译并提交候选", BUILT:"候选已编译", PUBLISH:"推送候选分支", PUSHED:"分支已推送",
        PR:"关联 PR", SYNC:"核对 PR", TRACKING:"PR 进行中", MERGED:"已合入", CLOSED:"PR 已关闭",
        REJECTED:"代码已驳回", STOPPED:"任务已停止"
    };
    const actions = {
        APPROVE:"批准代码", REJECT:"驳回代码", REVIEW:"重新送审", PUBLISH:"推送候选分支",
        PR:"创建或关联 PR", SYNC:"更新 PR 状态", RETRY:"继续原阶段", ALLOW:"允许开始讨论", DENY:"驳回需求",
        REVOKE:"撤销待执行的授权"
    };
    const steps = [
        ["讨论", "DISCUSSION", "ADOPT", "STOPPED"], ["设计", "KUN", "CLAUDE"], ["实施", "IMPLEMENT", "REVIEW"],
        ["复核与审批", "CRITIQUE", "PENDING", "APPROVE", "REJECTED"], ["交付与 PR", "BUILT", "PUBLISH", "PUSHED",
            "PR", "SYNC", "TRACKING", "MERGED", "CLOSED"]
    ];
    let page, detail, selected = "", view = "discussion", offset = 0;
    let epoch = 0, timer, saving = false, nonce = "", patch = null;
    const checkId = value => /^[a-f0-9]{8}-[a-f0-9-]{27}$/.test(value || "");
    const short = value => value?.slice(0, 8);
    const label = job => job.phase === "DISCUSSION" ? states[job.status] || labels.DISCUSSION : labels[job.phase];
    const failed = job => job.paused || job.problem || ["REJECTED", "STOPPED"].includes(job.phase);
    const taskPath = id => endpoint + "/" + id;

    function feedback(text = "") {
        $("devNotice").textContent = text;
        $("devNotice").hidden = !text;
    }

    function address(id) {
        const url = new URL(location.href);
        if (id) url.searchParams.set("development", id);
        else url.searchParams.delete("development");
        history.replaceState(null, "", url);
    }

    function show(section) {
        for (const id of ["devTask", "devForm", "devWelcome"]) $(id).hidden = id !== section;
    }

    function button(parent, caption, handler, primary = false) {
        const b = append(parent, "button", caption, primary ? "primary" : "");
        b.type = "button";
        b.onclick = handler;
        return b;
    }

    function renderList() {
        const list = $("devList");
        const top = list.scrollTop, left = list.scrollLeft;
        list.replaceChildren();
        for (const row of page.items) {
            const item = button(list, "", () => select(row.id));
            item.setAttribute("aria-current", String(row.id === selected));
            append(item, "span", row.title);
            append(item, "small", short(row.id) + " · " + (row.paused ? "已暂停" : label(row)));
        }
        if (!page.items.length) append(list, "p", "还没有开发任务");
        list.scrollTop = top;
        list.scrollLeft = left;
        $("devNew").disabled = !page.enabled || !page.access.submit || saving;
        $("devPaging").hidden = !offset && !page.more;
        $("devPrev").disabled = !offset;
        $("devNext").disabled = !page.more;
        $("devProject").textContent = config ? config.projectId + " · " + config.environment : "";
    }

    function compose() {
        if (!page.enabled || !page.access.submit) {
            const box = $("devWelcome");
            box.replaceChildren();
            append(box, "h2", page.enabled ? "当前账号只能查阅记录" : "尚未启用自动开发");
            append(box, "p", page.enabled ? "收到待审任务后，可在这里打开对应的变更。" :
                "请在 SayHi AI 源码仓库中准备本机授权文件，设置 SAYHI_DEV_PROFILE 后用 ./start.command --self 启动。");
            if (!page.enabled) append(box, "p", "配置示例见 docs/workbench.md。普通会话仍然只读。");
            show("devWelcome");
            return;
        }
        $("devScopeHeading").textContent = "允许修改 " + page.files.length + " 个文件 · 由本机配置限定";
        const files = $("devFiles");
        files.replaceChildren();
        for (const path of page.files) append(files, "li", path);
        const limit = page.runTokenLimit || config?.runTokenLimit;
        $("devCost").textContent = "本次会使用模型额度。Pi " + (limit ? "软上限 " + num(limit) : "按项目策略")
            + "，外部阶段软上限 " + num(page.externalTokenLimit) + " Token。";
        show("devForm");
    }

    function select(id) {
        if (saving || confirmBox.open) return;
        selected = id;
        feedback();
        detail = patch = null;
        view = "discussion";
        content.replaceChildren();
        heading.replaceChildren();
        address(id);
        if (page) renderList();
        if (id) show("devTask");
        else if (page) compose();
        refresh();
    }

    async function refresh() {
        clearTimeout(timer);
        const token = ++epoch;
        if (!desk.open || saving || confirmBox.open) return;
        try {
            const result = await api(endpoint + "?offset=" + offset);
            if (token !== epoch) return;
            const changed = !page || JSON.stringify(result) !== JSON.stringify(page);
            page = result;
            if (selected === null) selected = page.items[0]?.id || "";
            if (changed) {
                if (!page.access.approve && !page.access.publish) patch = null;
                renderList();
            }
            if (!selected) {
                if (changed || $("devForm").hidden && $("devWelcome").hidden) compose();
                return;
            }
            const job = await api(taskPath(selected));
            if (token !== epoch || job.id !== selected) return;
            if (JSON.stringify(job) !== JSON.stringify(detail) || changed) {
                const start = !detail;
                if (job.reviewId !== detail?.reviewId) patch = null;
                detail = job;
                if (start && job.phase === "PENDING") view = "changes";
                if (start && job.board?.build) view = "delivery";
                render();
            }
        } catch (e) {
            if (token !== epoch) return;
            if ([401, 403, 404].includes(e.status)) {
                patch = detail = null;
                content.replaceChildren();
                heading.replaceChildren();
                show("");
            }
            feedback(e.message);
        } finally {
            if (token === epoch && desk.open && !confirmBox.open) {
                timer = setTimeout(refresh, detail && !document.hidden ? 3500 : 12000);
            }
        }
    }

    function action(parent, key, digest, primary = false) {
        const job = detail;
        return button(parent, actions[key], () => confirm(job, key, digest), primary);
    }

    function render() {
        const job = detail;
        show("devTask");
        heading.replaceChildren();
        const lead = append(heading, "div", undefined, "devLead");
        const source = job.source === "FEISHU" ? "飞书群" : "Web";
        const code = append(lead, "small", source + " · " + short(job.id) + " · " + job.target);
        code.title = job.id;
        const link = append(lead, "a", "打开原始讨论 ↗");
        link.href = location.pathname + "#" + job.threadId + "/" + job.id;
        link.target = "_blank";
        link.rel = "noopener";
        const title = append(heading, "div", undefined, "devHeading");
        append(title, "h2", job.message.length > 55 ? job.message.slice(0, 55) + "…" : job.message);
        const waiting = job.phase === "PENDING" || ["PENDING_APPROVAL", "WAITING_USER"].includes(job.status);
        append(title, "span", (job.problem ? "暂停 · " : "") + label(job),
            "devStatus" + (failed(job) ? " halt" : waiting ? " wait" : ""));
        const track = append(heading, "ol", undefined, "devTrack");
        const index = steps.findIndex(step => step.includes(job.phase));
        steps.forEach(([name], i) => append(track, "li", name, i < index ? "done" :
            i === index ? failed(job) ? "blocked" : "now" : ""));
        if (job.problem) {
            const warning = append(heading, "div", job.problem, "bad");
            if (job.canPublish) action(warning, "RETRY", String(job.revision));
            if (job.phase === "APPROVE" && job.canPublish) action(warning, "REVIEW", job.reviewId);
        }
        if (job.status === "PENDING_APPROVAL" && projectPath && job.canApprove) {
            const controls = append(heading, "div", undefined, "devButtons");
            action(controls, "ALLOW", job.id, true);
            action(controls, "DENY", job.id);
            append(controls, "small", "此处只审批本次角色讨论");
        }
        if (job.status === "WAITING_USER") append(heading, "p", "请打开原始讨论查看待补答问题。");
        if (job.phase === "STOPPED" && job.status !== "SUCCEEDED") {
            append(heading, "p", "原始讨论" + states[job.status] + "。本次开发结束，继续前请先核对记录，再提交新需求。");
        }
        displayView(false);
    }

    function displayView(reset) {
        for (const tab of tabs) tab.setAttribute("aria-pressed", String(tab.dataset.view === view));
        const top = reset ? 0 : content.scrollTop;
        content.replaceChildren();
        if (!detail) return;
        if (view === "discussion") renderDevelopmentHistory(content, detail, eventLabel);
        if (view === "changes") changes(detail);
        if (view === "delivery") delivery(detail);
        if (view === "events") events(detail);
        content.scrollTop = top;
    }

    function changes(job) {
        const review = job.board.review;
        if (!review?.patchSha || !Array.isArray(review.paths)) {
            append(content, "p", "候选补丁尚未生成。完成实施后，这里会展示文件清单、差异与独立复核意见。");
            return;
        }
        const box = append(content, "div", undefined, "devStrip");
        append(box, "b", "审查版本 · " + review.paths.length + " 个文件");
        append(box, "code", job.reviewId);
        const paths = append(box, "ul", undefined, "devPaths");
        for (const name of review.paths) append(paths, "li", name);
        if (review.body) {
            append(content, "h3", "Claude Code · 补丁复核");
            append(content, "p", review.body);
        }
        if (!page.access.approve && !page.access.publish) {
            append(content, "small", "完整差异仅向有代码审批权限的账号开放。");
            return;
        }
        const controls = append(content, "div", undefined, "devButtons");
        if (!patch) {
            button(controls, "查看完整差异", async event => {
                event.currentTarget.disabled = true;
                try {
                    const text = await api(taskPath(job.id) + "/patch/" + job.reviewId);
                    if (job.id !== detail?.id || job.reviewId !== detail?.reviewId) return;
                    patch = text;
                    displayView(false);
                } catch (e) {
                    feedback(e.message);
                    displayView(false);
                }
            }, true);
        }
        if (job.phase === "PENDING" && !job.busy && review.confirmed) {
            if (job.canApprove) {
                if (patch) action(controls, "APPROVE", job.reviewId, true);
                action(controls, "REJECT", job.reviewId);
            } else append(controls, "small", "需要另一位有权限的审批人");
            if (job.canPublish) action(controls, "REVIEW", job.reviewId);
        }
        if (!patch) return;
        append(content, "h3", "完整差异");
        const pre = append(content, "pre", undefined, "devDiff");
        for (const line of patch.split("\n")) {
            const style = /^(diff --git |@@ |--- |\+\+\+ )/.test(line) ? "fileHead" :
                line.startsWith("+") ? "add" : line.startsWith("-") ? "del" : "";
            append(pre, "span", line, style);
        }
    }

    function delivery(job) {
        const {build, pushed, pr} = job.board;
        const box = append(content, "div", undefined, "devStrip");
        append(box, "b", "受审基线 · " + job.target);
        append(box, "code", job.base);
        if (!build) {
            append(content, "p", "批准当前补丁后，Hub 才会离线编译候选并创建本地提交。");
            return;
        }
        append(box, "h3", build.skipped ? "已编译 · 跳过测试" : "已编译");
        append(box, "code", build.commit);
        if (pushed) append(box, "p", "远端分支 " + pushed.head);
        if (pr) {
            const link = append(content, "a", "GitHub PR #" + pr.number + " ↗");
            link.href = pr.url;
            link.target = "_blank";
            link.rel = "noopener noreferrer";
            append(content, "h3", {OPEN:"进行中", MERGED:"已合入", CLOSED_UNMERGED:"已关闭，未合入"}[pr.status] || "尚未核对");
            if (pr.checkedAt) append(content, "small", "上次核对 · " + time(pr.checkedAt) + " 北京时间");
            if (pr.mergeCommit) append(content, "p", "合入提交 " + pr.mergeCommit);
            if (["TRACKING", "CLOSED"].includes(job.phase) && !job.busy && (page.access.submit || page.access.approve)) {
                action(content, "SYNC", job.reviewId);
            }
            return;
        }
        if (!page.repository) {
            append(content, "p", "当前本机配置未开放 GitHub 发布。");
            return;
        }
        append(content, "p", "目标仓库 " + page.repository + " · " + page.title);
        if (!job.canPublish || job.problem) return;
        if (job.phase === "BUILT") action(content, "PUBLISH", build.buildId, true);
        if (job.phase === "PUSHED") action(content, "PR", pushed.publishId, true);
        if (["PUBLISH", "PR"].includes(job.phase) && !job.busy) {
            action(content, "REVOKE", String(job.revision));
        }
    }

    function events(job) {
        append(content, "small", "北京时间 · 按操作时间排列");
        const list = append(content, "ol", undefined, "devEvents");
        for (const event of job.events) {
            const row = append(list, "li");
            append(row, "b", eventLabel(event));
            append(row, "small", time(event.at) + " · " + event.actor + (event.reviewId ? " · " + short(event.reviewId) : ""));
            if (event.note) append(row, "p", event.note);
        }
        append(content, "p", "任务编号 " + job.id);
        append(content, "small", "本机作业编号 " + job.key);
    }

    function confirm(job, key, digest) {
        if (saving || job.id !== selected || confirmBox.open) return;
        clearTimeout(timer);
        ++epoch;
        const effects = {
            ALLOW:"仅允许 Pi 开始角色讨论。后续有独立的代码审批。",
            DENY:"结束这次需求，不再开始讨论。",
            APPROVE:"已查看完整差异。确认后只编译和提交这一版候选，不推送。",
            REJECT:"拒绝本版变更并结束任务，已生成的记录仍可查阅。",
            REVIEW:"重新读取本机候选。补丁变化后需重新调用 Claude Code 复核并审批。",
            PUBLISH:"向 " + page.repository + " 推送候选分支。不会修改目标分支或合并。",
            PR:"核对 " + page.repository + " 现有 PR。若没有匹配项且配置了令牌，将创建 PR。",
            SYNC:"向 GitHub 只读核对原 PR 的仓库、分支、提交和状态。",
            REVOKE:"仅撤销仍在排队的推送或建单授权。已经开始执行的操作不能撤回。",
            RETRY:"确认已核对本机客户端、回执和作业锁。继续原阶段，可能使用模型额度或执行原先授权的发布操作。"
        };
        $("devConfirmationTitle").textContent = actions[key] + " · " + short(job.id);
        $("devConsequence").textContent = effects[key];
        $("devDigest").textContent = digest;
        $("devNote").value = "";
        $("devReason").hidden = !["APPROVE", "REJECT", "ALLOW", "DENY"].includes(key);
        $("devNote").required = key === "REJECT" || key === "DENY";
        $("devConfirm").onclick = async () => {
            const note = $("devNote").value.trim();
            if ($("devNote").required && !note) {
                $("devNote").value = "";
                $("devNote").reportValidity();
                return;
            }
            saving = true;
            $("devConfirm").disabled = true;
            try {
                if (key === "ALLOW" || key === "DENY") {
                    await api("/runs/" + job.id + "/decision", {approve:key === "ALLOW", note});
                } else {
                    await api(taskPath(job.id) + "/actions", {action:key, digest, note});
                }
                if (key === "APPROVE") view = "delivery";
                feedback();
                confirmBox.close();
            } catch (e) {
                confirmBox.close();
                feedback(e.message);
            } finally {
                saving = false;
                $("devConfirm").disabled = false;
            }
        };
        confirmBox.showModal();
    }

    $("devForm").onsubmit = async event => {
        event.preventDefault();
        const message = $("devMessage").value.trim();
        if (saving || !message) return;
        saving = true;
        ++epoch;
        nonce ||= crypto.randomUUID();
        $("devSubmit").disabled = $("devMessage").disabled = true;
        try {
            const result = await api(endpoint, {nonce, message});
            $("devMessage").value = nonce = "";
            offset = 0;
            selected = result.id;
            address(selected);
            view = "discussion";
            detail = patch = null;
            feedback();
        } catch (e) {
            feedback(e.message);
        } finally {
            saving = false;
            $("devSubmit").disabled = $("devMessage").disabled = false;
            refresh();
        }
    };
    $("devMessage").oninput = () => { nonce = ""; };
    $("devCancel").onclick = () => confirmBox.close();
    confirmBox.oncancel = event => { if (saving) event.preventDefault(); };
    confirmBox.onclose = refresh;
    for (const tab of tabs) tab.onclick = () => { view = tab.dataset.view; displayView(true); };
    $("devRefresh").onclick = () => { feedback(); refresh(); };
    $("devPrev").onclick = () => { offset = Math.max(0, offset - 20); refresh(); };
    $("devNext").onclick = () => { offset += 20; refresh(); };
    $("devNew").onclick = () => { select(""); $("devMessage").focus(); };
    $("devClose").onclick = () => { if (!saving) desk.close(); };
    desk.oncancel = event => { if (saving) event.preventDefault(); };
    desk.onclose = () => {
        ++epoch;
        clearTimeout(timer);
        address("");
        feedback();
        detail = patch = page = null;
        content.replaceChildren();
    };
    function open(id) {
        offset = 0;
        selected = id || null;
        view = "discussion";
        heading.replaceChildren();
        show("");
        desk.showModal();
        refresh();
    }
    $("openDevelopment").onclick = () => open();
    const id = new URL(location.href).searchParams.get("development");
    if (checkId(id)) open(id);

    function eventLabel(event) {
        return actions[event.action] || {SUBMIT:"提交需求", PAUSE:"已暂停"}[event.action] || labels[event.phase];
    }
})();
