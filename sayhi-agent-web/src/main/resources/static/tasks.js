"use strict";

// 只显示跨话题摘要。打开原轮时由新页面重新获取该项目的授权和任务详情。
(() => {
    const board = $("taskBoard");
    const view = $("taskView");
    const status = $("taskStatus");
    const feedback = $("taskFeedback");
    const rows = $("taskRows");
    const more = $("moreTasks");
    let nextCursor;
    let revision = 0;

    function showTask(item) {
        const row = append(rows, "li");
        const label = status.querySelector('option[value="' + item.status + '"]').textContent;
        append(row, "span", label, "taskState " + item.status);
        const details = append(row, "div");
        append(details, "b", teamModes[item.type] || "单角色问答");
        const id = append(details, "code", item.runId.slice(0, 8));
        id.title = item.runId;
        append(details, "small", time(item.createdAt) + " · 话题 " + item.threadId.slice(0, 8));
        const link = append(row, "a", "打开原轮 ↗");
        link.href = "#" + item.threadId + "/" + item.runId;
        link.target = "_blank";
        link.rel = "noopener";
        link.setAttribute("aria-label", "在新标签页打开任务 " + item.runId);
    }

    async function loadTasks(cursor) {
        const version = ++revision;
        const query = new URLSearchParams({view:view.value});
        if (status.value) query.set("status", status.value);
        if (cursor) query.set("cursor", cursor);
        else {
            rows.replaceChildren();
            rows.scrollTop = 0;
            nextCursor = null;
        }
        more.hidden = true;
        feedback.className = "";
        feedback.textContent = "正在读取项目任务…";
        rows.setAttribute("aria-busy", "true");
        try {
            const page = await api("/runs?" + query);
            if (version !== revision) return;
            for (const item of page.items) showTask(item);
            nextCursor = page.nextCursor;
            if (rows.childElementCount) {
                feedback.textContent = "已显示 " + rows.childElementCount + " 项 · 按提交顺序从新到旧";
            } else {
                feedback.textContent = status.value || view.value === "mine"
                    ? "没有符合当前筛选条件的任务。"
                    : "当前项目暂无待补答、待审批、排队、运行、中断或失败的任务。";
            }
        } catch (e) {
            if (version !== revision) return;
            feedback.className = "bad";
            feedback.textContent = e.message;
        } finally {
            if (version === revision) {
                rows.setAttribute("aria-busy", "false");
                more.hidden = !nextCursor;
            }
        }
    }

    $("projectTasks").onclick = () => {
        $("taskScope").textContent = config.projectId + " · " + config.environment;
        $("taskMine").textContent = config.mode === "MANAGED" ? "我提交的" : "本机提交";
        board.showModal();
        loadTasks();
    };
    $("closeTaskBoard").onclick = () => board.close();
    board.onclose = () => { revision++; };
    view.onchange = status.onchange = $("refreshTasks").onclick = () => loadTasks();
    more.onclick = () => loadTasks(nextCursor);
})();
