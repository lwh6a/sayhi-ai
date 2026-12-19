"use strict";

(() => {
    const board = $("usageBoard");
    const form = $("usageQuery");
    const feedback = $("usageFeedback");
    const download = $("downloadUsage");
    const labels = {FINAL:"最终确认", NOT_SENT:"未发送", PENDING:"待确认", PROVISIONAL:"暂计",
        INCOMPLETE:"不完整", UNKNOWN:"历史来源未知"};
    const day = 24 * 60 * 60 * 1000;
    let revision = 0;

    function clearResult() {
        revision++;
        if (download.hasAttribute("href")) URL.revokeObjectURL(download.href);
        download.removeAttribute("href");
        download.hidden = $("usageResult").hidden = true;
        feedback.className = "";
        feedback.textContent = "";
    }

    function figure(title, steps, tokens) {
        const box = append($("usageFigures"), "div");
        append(box, "small", title + " · " + num(steps) + " 步");
        append(box, "strong", steps ? num(tokens.total) : "—");
    }

    function render(report) {
        const stamp = time(report.generatedAt);
        if (!report.steps) {
            feedback.textContent = "所选范围内没有步骤 · " + stamp;
            return;
        }
        feedback.textContent = stamp + " 生成 · 共 " + num(report.steps) + " 步，含未发送 "
            + num(report.notSentSteps) + " 步";
        $("usageFigures").replaceChildren();
        figure("已确认 Token", report.finalSteps, report.confirmed);
        figure("未确认记录值", report.unconfirmedSteps, report.unconfirmed);
        const rows = $("usageRows");
        const headings = rows.closest("table").tHead.rows[0].cells;
        rows.replaceChildren();
        for (const group of report.groups) {
            const row = append(rows, "tr");
            const model = append(row, "th", names[group.role] || group.role || "未知角色");
            model.scope = "row";
            append(model, "small", (group.provider || "未知") + " / " + (group.model || "未知"));
            append(row, "td", labels[group.usageState], group.usageState);
            const u = group.tokens;
            for (const value of [u.total, group.steps, u.input, u.output, u.cacheRead, u.cacheWrite]) {
                const cell = append(row, "td", num(value));
                cell.dataset.label = headings[cell.cellIndex].textContent;
            }
        }
        $("usageResult").hidden = false;
    }

    async function query() {
        clearResult();
        const current = revision;
        const from = Date.parse($("usageFrom").value + "+08:00");
        const to = Date.parse($("usageTo").value + "+08:00");
        if (!(from < to) || to - from > 31 * day) {
            feedback.className = "bad";
            feedback.textContent = "开始时间须早于结束时间，范围最多 31 天。";
            return;
        }
        feedback.textContent = "正在汇总本项目的 Pi 用量…";
        try {
            const params = new URLSearchParams({from, to, view:$("usageView").value});
            const response = await hubResponse("/usage?" + params);
            // 一次请求保留同一份原文。下载时不重新取数，进行中的步骤也能与页面核对。
            const blob = await response.blob();
            const report = JSON.parse(await blob.text());
            if (current !== revision) return;
            render(report);
            download.href = URL.createObjectURL(blob);
            download.download = "pi-usage-" + report.view + "-" + from + "-" + to + ".json";
            download.hidden = false;
        } catch (e) {
            if (current !== revision) return;
            feedback.className = "bad";
            feedback.textContent = e.message;
        }
    }

    $("projectUsage").onclick = () => {
        $("usageScope").textContent = config.projectId + " · " + config.environment;
        $("usageMine").textContent = config.mode === "MANAGED" ? "我提交的" : "本机提交";
        const today = Date.now() + 8 * 60 * 60 * 1000;
        $("usageFrom").value = new Date(today).toISOString().slice(0, 10) + "T00:00";
        $("usageTo").value = new Date(today + day).toISOString().slice(0, 10) + "T00:00";
        board.showModal();
        query();
    };
    form.oninput = clearResult;
    form.onsubmit = event => {
        event.preventDefault();
        query();
    };
    $("closeUsage").onclick = () => board.close();
    board.onclose = clearResult;
})();
