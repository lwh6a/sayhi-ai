// 页面与下载共用相同的公开发言和统计口径。
function renderDevelopmentHistory(parent, detail, eventLabel) {
    "use strict";
    const d = detail || {};
    const speeches = Array.isArray(d.speeches) ? d.speeches : [];
    const board = d.board || {};
    const stages = Array.isArray(board.stages) ? board.stages : [];
    const order = [...new Set((d.events || []).map(event => event.reviewId).filter(Boolean))];
    const reviews = [...(board.reviews || [])].sort((a,b) => order.indexOf(a.reviewId) - order.indexOf(b.reviewId));

    const stageStates = {confirmed: "已确认", recorded: "用量已记录，执行未成功", pending: "待回执",
        missing: "尚无回执", conflict: "冲突"};
    const stageNames = {kun: "Kun 设计", claude: "Claude Code 设计复核", implement: "Claude Code 实施"};

    const known = v => (typeof v === "number" && isFinite(v)) ? v : null;
    const tokensOf = x => x ? known(x.tokens) : null;
    const external = known(board.externalRecorded);
    const stateText = s => states[s] || s || "未知";
    const usageText = n => n === null ? "用量未知" : num(n) + " Token";
    const meta = parts => parts.filter(p => p !== undefined && p !== null && p !== "").join(" · ");
    const speechUsage = s => s.tokens != null ? usageText(s.tokens)
        : meta([s.usageLabel, s.provisional != null ? "暂计 " + usageText(s.provisional) : null]);

    // 已知小计＝各非空 Pi 步 tokens ＋ 一次 externalRecorded；步骤/复核明细只展示，不重复累计。
    let piKnown = 0, piKnownSteps = 0, piUnknown = 0;
    speeches.forEach(s => {
        const t = tokensOf(s);
        if (t === null) piUnknown++;
        else { piKnown += t; piKnownSteps++; }
    });
    const hasKnown = piKnownSteps > 0 || external !== null;
    const totalKnown = piKnown + (external === null ? 0 : external);

    // 用量汇总
    const stats = append(parent, "div", "", "devStats");
    append(stats, "b", hasKnown ? num(totalKnown) + " Token" : "用量待确认");
    append(stats, "span", "Pi " + (piKnownSteps ? num(piKnown) : "待结算")
        + (piUnknown ? "（" + piUnknown + " 步未结算）" : ""));
    append(stats, "span", "外部 " + (external === null ? "待回执" : num(external)));
    append(stats, "small", "已记录用量含缓存");
    const btn = append(stats, "button", "下载讨论 Markdown");

    // 原始需求与各公开发言，按顺序完整展示
    append(parent, "b", "原始需求");
    const head = append(parent, "div", "", "line");
    append(head, "small", meta(["角色讨论", stateText(d.status)]));
    append(parent, "p", d.message || "（无需求文本）", "answer");
    speeches.forEach((s, i) => {
        if (!s) return;
        const role = s.role || "";
        const art = append(parent, "article", "", ["pm", "backend", "qa"].includes(role) ? role : "");
        const line = append(art, "div", "", "line");
        append(line, "b", "#" + (i + 1) + " " + (names[role] || role || "未知角色"));
        append(line, "small", meta([s.model, stateText(s.status), speechUsage(s), s.modelCalls + " 次响应", s.toolCalls + " 次工具"]));
        append(art, "p", s.body || "（无公开发言）", "answer");
    });

    // 本地执行板：设计、设计复核、实施分开；各版补丁复核独立列出
    const det = append(parent, "details");
    append(det, "summary", "Kun 设计与 Claude Code 实施、复核");
    det.open = true;
    if (!stages.length && !reviews.length) append(det, "p", "三方讨论完成后，这里会按顺序显示外部会话。");
    stages.forEach(st => {
        if (!st) return;
        const line = append(det, "div", "", "line");
        append(line, "b", stageNames[st.stage] || st.stage || "未知步骤");
        append(line, "small", meta([st.model, stageStates[st.status] || st.status, usageText(tokensOf(st))]));
        if (st.body) append(det, "p", st.body, "answer");
    });
    reviews.forEach((r, i) => {
        if (!r) return;
        const line = append(det, "div", "", "line");
        append(line, "b", "补丁复核 第" + (i + 1) + "版");
        append(line, "small", meta([r.model, stageStates[r.status], usageText(tokensOf(r))]));
        if (r.reviewId) append(det, "div", "reviewId：" + r.reviewId, "line");
        if (r.body) append(det, "p", r.body, "answer");
    });
    append(det, "small", "步骤与复核用量已含在外部已知用量中，此处仅展示明细。");

    // 本机 Markdown：引用文本每行四个空格缩进成代码块，防恶意 markdown；不含 JSON/凭据/日志/diff/私有推理
    const mdQuote = text => String(text == null ? "" : text)
        .split(/\r\n|\r|\n/).map(l => "    " + l).join("\n");
    const mdUsage = n => n === null ? "未知" : num(n) + " Token";
    function buildMarkdown() {
        const L = ["# 开发任务 " + (d.id || ""), "",
            "- 状态：" + stateText(d.status), "- 阶段：" + (d.phase || "未知"), "",
            "## 原始需求", "", mdQuote(d.message || "（无需求文本）"), "",
            "## 公开发言（按顺序）"];
        speeches.forEach((s, i) => {
            if (!s) return;
            L.push("", "### " + (i + 1) + ". " + (names[s.role] || s.role || "未知角色"), "",
                "- 模型：" + (s.model || "未知"),
                "- 状态：" + stateText(s.status),
                "- 用量：" + speechUsage(s), "- 响应和工具调用：" + s.modelCalls + " / " + s.toolCalls, "",
                mdQuote(s.body || "（无公开发言）"));
        });
        L.push("", "## 设计与实施");
        if (!stages.length) L.push("", "暂无记录。");
        stages.forEach(st => {
            if (!st) return;
            L.push("", "### " + (stageNames[st.stage] || st.stage || "未知步骤") + " · "
                + meta([st.model, stageStates[st.status] || st.status, mdUsage(tokensOf(st))]));
            if (st.body) L.push("", mdQuote(st.body));
        });
        L.push("", "## 补丁复核");
        if (!reviews.length) L.push("", "暂无记录。");
        reviews.forEach((r, i) => {
            if (!r) return;
            L.push("", "### 第" + (i + 1) + "版", "",
                "- reviewId：" + (r.reviewId || "未知"),
                "- 模型：" + (r.model || "未知"),
                "- 状态：" + (r.status || "未知") + "（" + (r.confirmed ? "已确认" : "未确认") + "）",
                "- 用量：" + mdUsage(tokensOf(r)));
            if (r.body) L.push("", mdQuote(r.body));
        });
        L.push("", "## 用量（含缓存）", "",
            "- Pi 讨论已知：" + (piKnownSteps ? num(piKnown) + " Token" : "未知")
                + (piUnknown ? "（另有 " + piUnknown + " 步未知，未计入）" : ""),
            "- 外部执行已知（含各版复核，只计一次）：" + mdUsage(external),
            "- 已知小计：" + (hasKnown ? num(totalKnown) + " Token" : "未知（暂无已知用量）"), "",
            "Pi 暂计与未确认用量不计入已知小计。请在项目工作台核对最新状态。");
        if (d.events?.length) {
            L.push("", "## 操作记录（北京时间）", "");
            for (const e of d.events) {
                L.push(mdQuote(meta([time(e.at), e.actor, eventLabel(e), e.reviewId])));
            }
        }
        if (board.build) {
            L.push("", "## 交付", "", mdQuote(meta(["候选提交", board.build.commit])));
        }
        if (board.pr?.url) {
            const pr = board.pr;
            L.push("", mdQuote(meta([pr.url, pr.status || "待核对", pr.checkedAt && time(pr.checkedAt), pr.mergeCommit])));
        }
        return L.join("\n") + "\n";
    }
    btn.type = "button";
    btn.addEventListener("click", () => {
        const blob = new Blob([buildMarkdown()], {type: "text/markdown;charset=utf-8"});
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = "development-" + String(d.id || "task").replace(/[^A-Za-z0-9_-]+/g, "-") + ".md";
        document.body.append(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 30000);
    });
}
