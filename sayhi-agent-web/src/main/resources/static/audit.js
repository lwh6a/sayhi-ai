"use strict";

const showAudit = (() => {
    const board = $("auditBoard");
    const list = $("auditRows");
    const more = $("moreAudit");
    const feedback = $("auditFeedback");
    const download = $("downloadAudit");
    const actions = {SUBMIT:"提交任务", APPROVE:"审批通过", REJECT:"驳回", CLAIM:"领取任务",
        STEP_START:"领取步骤", STEP_FINISH:"步骤完成", STEP_FAIL:"步骤失败", STOP:"请求停止",
        CANCEL:"撤回", WAIT:"等待补答", ANSWER:"已补答", TERMINATE:"终止", SUMMARY:"请求汇总",
        FINISH:"任务结束", RECOVER:"重启恢复"};
    let revision = 0;
    let selected = "";
    let rows = [];
    let before = null;

    function clear() {
        revision++;
        rows = [];
        before = null;
        list.replaceChildren();
        if (download.hasAttribute("href")) URL.revokeObjectURL(download.href);
        download.removeAttribute("href");
        download.hidden = more.hidden = true;
    }

    function render(item) {
        const row = append(list, "li");
        const details = append(row, "div");
        append(details, "b", actions[item.action] + (item.stepNo ? " · 第 " + item.stepNo + " 步" : ""));
        append(details, "span", states[item.status], "taskState " + item.status);
        append(details, "small", time(item.occurredAt) + " · " + item.actor + " · #" + item.eventId);
        if (item.code) append(details, "code", item.code);
        if (!selected) {
            const filter = append(row, "button", item.runId.slice(0, 8) + " ↗");
            filter.setAttribute("aria-label", "仅查看任务 " + item.runId);
            filter.onclick = () => open(item.runId);
        }
    }

    async function query() {
        const current = revision;
        more.disabled = true;
        feedback.className = "";
        feedback.textContent = "正在读取操作记录…";
        const params = new URLSearchParams({limit:"40"});
        if (selected) params.set("runId", selected);
        if (before) params.set("before", before);
        try {
            const page = await api("/audit?" + params);
            if (current !== revision) return;
            before = page.nextBefore;
            rows.push(...page.items);
            page.items.forEach(render);
            feedback.textContent = rows.length ? "已显示 " + num(rows.length) + " 条记录" : "暂无记录。历史任务不补记操作。";
            more.hidden = !before;
            if (download.hasAttribute("href")) URL.revokeObjectURL(download.href);
            const payload = {projectId:config.projectId, environment:config.environment, items:rows, nextBefore:before};
            download.href = URL.createObjectURL(new Blob([JSON.stringify(payload, null, 2)], {type:"application/json"}));
            download.download = "audit-" + (selected || config.projectId) + ".json";
            download.hidden = !rows.length;
        } catch (error) {
            if (current !== revision) return;
            feedback.className = "bad";
            feedback.textContent = error.message;
        } finally {
            if (current === revision) more.disabled = false;
        }
    }

    function open(id = "") {
        clear();
        selected = id;
        $("auditScope").textContent = config.projectId + " · " + config.environment + " · " + (id || "项目全部任务");
        $("allAudit").hidden = !id;
        if (!board.open) board.showModal();
        query();
    }

    $("projectAudit").onclick = $("allAudit").onclick = () => open();
    $("refreshAudit").onclick = () => open(selected);
    $("closeAudit").onclick = () => board.close();
    board.onclose = clear;
    more.onclick = query;
    return open;
})();
