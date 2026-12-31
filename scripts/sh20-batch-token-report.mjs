// SH-20 · 按工单、阶段和模型核对整批 Token（只读）
// 用法：node scripts/sh20-batch-token-report.mjs --project <项目标识> --ticket <工单标识> [--ticket <工单标识> ...]
// 只请求固定环回本机 Hub 的只读 GET 接口（/api/external/...）；不写盘、不读数据库、不启动模型、不调用任何写接口。
// 仅向标准输出打印中文 Markdown；不输出正文、原始报错、会话、路径与凭据。
// 口径完全沿用本机 Hub 只读用量账本（明细已按工单+尝试+事件去重，回执与复核分片不重复加总），本脚本不再二次累加。

const HOST = "127.0.0.1";
const DEFAULT_PORT = 8098;
const TIMEOUT_MS = 15000;
const ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
// 项目标识与项目键前半段保持同一写法，避免环境变量接受而参数被拒。
const PROJECT_ID = /^[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,99}$/;
// 模型与阶段允许 `:`（如 `qwen2.5:32b`、Bedrock `:0`）与 `@`（如 Vertex `@20241022`）。
const LABEL = /^[A-Za-z0-9][A-Za-z0-9._/+:@ -]{0,63}$/;
const PROJECT_KEY = /^[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,99}~[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,49}$/;
const MAX_SAFE = BigInt(Number.MAX_SAFE_INTEGER);
const CATEGORIES = ["execution", "scheduling"];
const STATUSES = new Set(["KNOWN", "REPORTED_ZERO", "UNKNOWN"]);
const CATEGORY_TITLE = {execution: "执行用量", scheduling: "调度用量（单列，不并入执行）"};
const USAGE = "用法：node scripts/sh20-batch-token-report.mjs --project <项目标识> --ticket <工单标识> [--ticket <工单标识> ...]";

// 自造错误带标记，外层只回显固定文案，不回显系统错误里的本机路径、原始输出或正文。
function stop(text) {
    const error = new Error(text);
    error.sh = true;
    throw error;
}

function isPlainObject(value) {
    return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

function isCount(value) {
    return typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
}

// 账本数值只接受非负安全整数；缺失、负值、非整数与超出安全范围一律按未知处理。
function count(value) {
    return isCount(value) ? BigInt(value) : null;
}

function cellText(value) {
    return value.replace(/[\\|]/g, "\\$&").replace(/[\u0000-\u001f\u007f]/g, "");
}

// 服务端返回的工单标识只做安全校验（非空、不含控制字符、长度受限）：参数侧仍用严格格式，
// 避免项目下无关历史工单的写法阻断本次核对。
function isRunKey(value) {
    return typeof value === "string" && value.trim() !== "" && value.length <= 200
        && !/[\u0000-\u001f\u007f]/.test(value);
}

// 模型与阶段只输出通过校验的标识；缺失、为空或无法通过校验的写法一律按未知展示并标记该行不完整。
function label(value) {
    if (typeof value !== "string" || value.trim() === "") return {text: "未知", trusted: false};
    const trimmed = value.trim();
    return LABEL.test(trimmed) ? {text: trimmed, trusted: true} : {text: "未知", trusted: false};
}

function parseArgs(argv) {
    if (argv.length === 1 && (argv[0] === "--help" || argv[0] === "-h")) return {help: true};
    let project = null;
    const tickets = [];
    for (let i = 0; i < argv.length; i += 2) {
        const name = argv[i];
        const value = argv[i + 1];
        if (typeof value !== "string") stop(USAGE);
        if (name === "--project") {
            if (project !== null) stop(USAGE);
            project = value;
        } else if (name === "--ticket") {
            tickets.push(value);
        } else {
            stop(USAGE);
        }
    }
    if (project === null || tickets.length === 0) stop(USAGE);
    if (!PROJECT_ID.test(project) || tickets.some(ticket => !ID.test(ticket))) stop(USAGE);
    return {help: false, project, tickets};
}

// 沿用本机 Hub 现有身份机制：环回地址固定，凭据与项目键只从环境变量读取，不接受参数，不回显。
function identity() {
    const rawPort = (process.env.SAYHI_HUB_PORT ?? "").trim();
    const port = rawPort === "" ? DEFAULT_PORT : Number(rawPort);
    if (!Number.isInteger(port) || port < 1024 || port > 65535) stop("本机 Hub 端口配置无效");
    const headers = {Accept: "application/json"};
    const token = (process.env.SAYHI_HUB_TOKEN ?? "").trim();
    if (token !== "") {
        if (/[^\x21-\x7e]/.test(token)) stop("本机 Hub 访问凭据格式无效");
        headers.Authorization = `Bearer ${token}`;
    }
    const key = (process.env.SAYHI_PROJECT_KEY ?? "").trim();
    if (key !== "") {
        if (!PROJECT_KEY.test(key)) stop("本机 Hub 项目键格式无效");
        headers["X-SayHi-Project"] = key;
    }
    return {origin: `http://${HOST}:${port}`, headers};
}

async function getJson(ctx, path) {
    let response;
    try {
        response = await fetch(ctx.origin + path, {
            method: "GET", headers: ctx.headers, redirect: "error", signal: AbortSignal.timeout(TIMEOUT_MS)
        });
    } catch (error) {
        stop(error?.name === "TimeoutError" ? "请求本机 Hub 超时" : "无法连接本机 Hub 或重定向被拒");
    }
    let origin = "";
    try {
        origin = new URL(response.url).origin;
    } catch {
        stop("响应来源无法确认");
    }
    if (origin !== ctx.origin) stop("响应来源不是预期的本机 Hub");
    if (response.status === 401 || response.status === 403) stop("身份未通过本机 Hub 校验");
    if (response.status === 409) stop("本机 Hub 项目或环境与请求不一致");
    if (response.status === 404) stop("本机 Hub 未提供该只读接口或外部执行未启用");
    if (!response.ok) stop(`本机 Hub 只读接口返回 HTTP ${response.status}`);
    const type = (response.headers.get("content-type") ?? "").toLowerCase();
    if (!type.includes("application/json")) stop("本机 Hub 响应不是 JSON");
    try {
        return await response.json();
    } catch {
        stop("本机 Hub 响应正文不是合法 JSON");
    }
}

// 沿 parentRunId 向上找到真实根工单；上级缺失、关联字段异常、标识不在列表或成环时停在当前层并标记关系不完整。
// 约定：map 中不存在该键=上级不在列表；值为 null=关联字段类型异常；值为空串=未声明上级（按根工单处理）。
function resolveRoot(parentOf, ticket) {
    let current = ticket;
    const seen = new Set([current]);
    for (;;) {
        const parent = parentOf.get(current);
        if (parent === null) return {root: current, broken: true};
        if (parent === undefined || parent === "") return {root: current, broken: parent === undefined};
        if (!parentOf.has(parent) || seen.has(parent)) return {root: current, broken: true};
        seen.add(parent);
        current = parent;
    }
}

// 列出 root 之下的全部后代工单及其层级（直接子工单为 1）；用于判断账本是否漏掉更深层工单。
function descendants(parentOf, root) {
    const childrenOf = new Map();
    for (const [id, parent] of parentOf.entries()) {
        if (typeof parent !== "string" || parent === "" || parent === id) continue;
        if (!childrenOf.has(parent)) childrenOf.set(parent, []);
        childrenOf.get(parent).push(id);
    }
    const levels = new Map();
    const seen = new Set([root]);
    let frontier = [root];
    let depth = 0;
    while (frontier.length > 0) {
        depth += 1;
        const next = [];
        for (const id of frontier) {
            for (const child of childrenOf.get(id) ?? []) {
                if (seen.has(child)) continue;
                seen.add(child);
                levels.set(child, depth);
                next.push(child);
            }
        }
        frontier = next;
    }
    return levels;
}

function newRow(root, category, model, stage) {
    return {
        root, category, model, stage,
        known: 0n, knownCount: 0, zeroCount: 0, unknown: 0, degraded: 0,
        rawKnownCount: 0, rawZeroCount: 0, rawUnknownCount: 0,
        cache: 0n, cacheRows: 0, cacheUnknown: false, untrustedKnown: false, incomplete: false
    };
}

// 读取一个根工单的整组账本：只取账本明细（唯一事实来源），并与账本汇总逐项对账。
async function loadGroup(ctx, projectId, root, groupIds) {
    const path = `/api/external/projects/${encodeURIComponent(projectId)}/runs/${encodeURIComponent(root)}/aggregate`;
    const agg = await getJson(ctx, path);
    if (!isPlainObject(agg) || !isPlainObject(agg.run)) stop("整组汇总结构不符");
    if (agg.run.projectId !== projectId || agg.run.runId !== root) stop("整组汇总返回的项目或工单与请求不符");
    if (!Array.isArray(agg.runs) || !isPlainObject(agg.usage) || !isPlainObject(agg.usage.ledger)) {
        stop("整组汇总缺少用量账本");
    }
    const ledger = agg.usage.ledger;
    if (ledger.scope !== "GROUP" || !Array.isArray(ledger.entries)) stop("账本范围或明细结构不符");

    const localIds = new Set();
    for (const item of agg.runs) {
        if (!isPlainObject(item) || !isPlainObject(item.run)) stop("整组汇总结构不符");
        const id = item.run.runId;
        if (item.run.projectId !== projectId || !isRunKey(id)) {
            stop("整组汇总包含不属于该项目的工单");
        }
        localIds.add(id);
        if (groupIds.has(id)) stop("同一工单出现在多个根工单汇总中，无法保证只算一次");
        groupIds.add(id);
    }
    if (!localIds.has(root)) stop("整组汇总缺少所请求的根工单");

    const problems = [];
    if (!isCount(ledger.runCount) || ledger.runCount !== localIds.size) {
        problems.push("账本工单数与汇总工单数不一致");
    }
    if (!isCount(ledger.dedupedCount) || !isCount(ledger.unknownCount)) stop("账本汇总数值非法，无法核对");
    if (!isPlainObject(ledger.reconciliation) || typeof ledger.reconciliation.incompleteRecords !== "boolean") {
        problems.push("账本缺少完整性声明");
    } else if (ledger.reconciliation.incompleteRecords === true) {
        problems.push("账本声明部分记录未加载");
    }
    if (Array.isArray(ledger.warnings) && ledger.warnings.length > 0) problems.push("账本带有告警，未逐条展示");
    if (Array.isArray(agg.warnings) && agg.warnings.length > 0) problems.push("整组汇总带有告警，未逐条展示");
    // 汇总侧再核一次根工单身份：列表里缺少上级时，不能把子工单直接当成根工单展示。
    if (Object.hasOwn(agg.run, "parentRunId") && agg.run.parentRunId !== null) {
        const parent = agg.run.parentRunId;
        if (typeof parent !== "string") problems.push("汇总中根工单的关联字段类型异常，根工单判定不完整");
        else if (parent.trim() !== "") problems.push("汇总中该工单仍带上级工单，账本范围可能不完整");
    }

    const rows = {execution: new Map(), scheduling: new Map()};
    const entryIds = new Set();
    for (const entry of ledger.entries) {
        if (!isPlainObject(entry)) stop("账本明细结构不符");
        const {entryId, runId, category, status} = entry;
        if (typeof entryId !== "string" || entryId === "") stop("账本明细缺少唯一标识");
        if (entryIds.has(entryId)) stop("账本明细出现重复条目，无法保证不重复加总");
        entryIds.add(entryId);
        if (entry.projectId !== projectId) stop("账本明细不属于该项目");
        if (!localIds.has(runId)) stop("账本明细包含汇总之外的工单");
        if (!CATEGORIES.includes(category)) stop("账本明细类别未知");
        if (!STATUSES.has(status)) stop("账本明细状态未知");

        const model = label(entry.model);
        const stage = label(entry.stage);
        const key = `${model.text}\n${stage.text}`;
        const bucket = rows[category];
        let row = bucket.get(key);
        if (!row) {
            row = newRow(root, category, model.text, stage.text);
            bucket.set(key, row);
        }
        // 维度缺失或无法通过校验：标记该行不完整，且不得把该行报成已知零。
        if (!model.trusted || !stage.trusted) row.incomplete = true;

        const cacheIncluded = entry.cacheIncluded;
        const breakdownTrusted = entry.breakdownTrusted;
        if (typeof cacheIncluded !== "boolean" || typeof breakdownTrusted !== "boolean") {
            // 是否含缓存、细分是否可信都无从判断：缓存列不得显示为 0 或「不适用」。
            row.cacheUnknown = true;
            row.incomplete = true;
        }
        // 细分明确不可信同样属于未验证明细，即使该条未含缓存也要标记。
        if (breakdownTrusted === false) row.incomplete = true;
        if (cacheIncluded === true && breakdownTrusted !== true) row.cacheUnknown = true;

        // 账本原始状态计数只用于与账本汇总对账，不受降级影响。
        if (status === "KNOWN") row.rawKnownCount += 1;
        else if (status === "REPORTED_ZERO") row.rawZeroCount += 1;
        else row.rawUnknownCount += 1;

        if (status === "UNKNOWN") {
            row.unknown += 1;
            if (cacheIncluded === true) row.cacheUnknown = true;
            continue;
        }
        const total = count(entry.totalTokens);
        const accepted = status === "KNOWN" ? total !== null : total === 0n;
        if (!accepted) {
            // 数值缺失、非法或与状态矛盾：按未知计一笔，不进已知小计；原始状态计数仍参与对账。
            row.unknown += 1;
            row.degraded += 1;
            row.incomplete = true;
            if (cacheIncluded === true) row.cacheUnknown = true;
            continue;
        }
        if (status === "KNOWN") {
            row.known += total;
            row.knownCount += 1;
            // 该条计入已知小计但细分不可信：无法确认这一条里还含多少未细分的缓存读取。
            if (breakdownTrusted !== true) row.untrustedKnown = true;
        } else {
            row.zeroCount += 1;
        }
        if (cacheIncluded === true) {
            const cacheRead = breakdownTrusted === true ? count(entry.cacheReadTokens) : null;
            if (cacheRead === null || cacheRead > total) {
                // 细分不可信、缺失，或缓存读取大于该条总量（自相矛盾）：一律按未验证处理。
                row.cacheUnknown = true;
                row.incomplete = true;
            } else {
                row.cache += cacheRead;
                row.cacheRows += 1;
            }
        }
    }

    const totals = {};
    for (const category of CATEGORIES) {
        const list = [...rows[category].values()];
        const sum = {
            known: 0n, knownCount: 0, zeroCount: 0, unknown: 0, degraded: 0,
            rawKnownCount: 0, rawZeroCount: 0, rawUnknownCount: 0
        };
        for (const row of list) {
            // 该行已知小计里混有细分不可信的条目时，可信含缓存条目之外还可能漏计缓存读取，只把该行缓存列按未知处理。
            if (row.untrustedKnown && row.cacheRows > 0) row.cacheUnknown = true;
            if (row.known > MAX_SAFE || row.cache > MAX_SAFE) row.incomplete = true;
            sum.known += row.known;
            sum.knownCount += row.knownCount;
            sum.zeroCount += row.zeroCount;
            sum.unknown += row.unknown;
            sum.degraded += row.degraded;
            sum.rawKnownCount += row.rawKnownCount;
            sum.rawZeroCount += row.rawZeroCount;
            sum.rawUnknownCount += row.rawUnknownCount;
        }
        const metric = ledger[category];
        if (!isPlainObject(metric) || !["knownCount", "reportedZeroCount", "unknownCount"]
            .every(field => isCount(metric[field]))) {
            stop("账本汇总数值非法，无法核对");
        }
        if (metric.knownCount !== sum.rawKnownCount || metric.reportedZeroCount !== sum.rawZeroCount
            || metric.unknownCount !== sum.rawUnknownCount) {
            stop("账本明细与汇总不一致，无法保证不重复、不遗漏");
        }
        if (sum.degraded > 0) {
            // 已知条目数值缺失或非法：Token 总量无法逐项核对，只能按已知部分展示并标记不完整。
            problems.push("存在数值缺失或非法的已知条目，账本 Token 总量无法逐项核对");
        } else {
            if (!isCount(metric.totalTokens)) stop("账本汇总数值非法，无法核对");
            if (BigInt(metric.totalTokens) !== sum.known) {
                stop("账本明细与汇总不一致，无法保证不重复、不遗漏");
            }
        }
        totals[category] = sum;
    }
    if (ledger.unknownCount !== totals.execution.rawUnknownCount + totals.scheduling.rawUnknownCount) {
        stop("账本未知笔数与明细不一致");
    }

    return {root, rows, problems, totals, deduped: ledger.dedupedCount, localIds, structural: false};
}

// 账本层面的完整性：账本自身声明、告警、工单数、降级与关系异常。
function groupLedgerSound(group) {
    return group.problems.length === 0 && group.structural !== true;
}

// 整组层面的完整性：在账本层面之外，还要求该组所有行都没有未知笔数与未验证明细。
function groupSound(group) {
    if (!groupLedgerSound(group)) return false;
    return CATEGORIES.every(category => [...group.rows[category].values()]
        .every(row => row.unknown === 0 && !row.incomplete));
}

function format(value) {
    return value <= MAX_SAFE ? value.toString() : "未知";
}

function renderTable(title, groups, category, batchSound) {
    const lines = [`## ${title}`, "", "| 根工单 | 模型 | 阶段 | 已知小计 | 已含缓存读取 | 未知笔数 | 状态 |",
        "| --- | --- | --- | --- | --- | --- | --- |"];
    for (const group of groups) {
        const list = [...group.rows[category].values()]
            .sort((left, right) => (left.model < right.model ? -1 : left.model > right.model ? 1
                : left.stage < right.stage ? -1 : left.stage > right.stage ? 1 : 0));
        if (list.length === 0) {
            // 只有整批账本明确完整、且核对到确实没有该类别记录时，才把已知小计写成 0。
            lines.push(`| ${cellText(group.root)} | — | — | ${batchSound ? "0" : "未知"} | ${batchSound ? "不适用" : "未知"}`
                + ` | ${batchSound ? "0" : "未知"} | ${batchSound ? "完整" : "不完整"} |`);
            continue;
        }
        for (const row of list) {
            // batchSound 已含该行自身、所属根工单与整批的完整性：任一处存在未知笔数、字段缺失或未验证明细，
            // 都不报完整，也不输出确定的 0。同组内维度缺失的明细可能正属于某个具体 (模型, 阶段) 行。
            const complete = batchSound;
            const known = row.knownCount === 0 && row.zeroCount === 0 ? "未知"
                : !complete && row.known === 0n ? "未知" : format(row.known);
            // 缓存列只抑制确定的 0 与「不适用」：该行自身已核实的非零缓存读取照常列出，
            // 不因同批其他根工单、其他模型或阶段不完整而被抹成未知。
            const cache = row.cacheUnknown ? "未知"
                : row.cacheRows === 0 ? (complete ? "不适用" : "未知")
                : !complete && row.cache === 0n ? "未知" : format(row.cache);
            const unknown = !complete && row.unknown === 0 ? "未知" : String(row.unknown);
            lines.push(`| ${cellText(row.root)} | ${cellText(row.model)} | ${cellText(row.stage)} | ${known} | ${cache}`
                + ` | ${unknown} | ${complete ? "完整" : "不完整"} |`);
        }
    }
    lines.push("");
    return lines;
}

function render(args, groups, mapping, problems) {
    const sum = {
        execution: {known: 0n, counted: 0, unknown: 0},
        scheduling: {known: 0n, counted: 0, unknown: 0}
    };
    let deduped = 0n;
    for (const group of groups) {
        for (const category of CATEGORIES) {
            sum[category].known += group.totals[category].known;
            sum[category].counted += group.totals[category].knownCount + group.totals[category].zeroCount;
            sum[category].unknown += group.totals[category].unknown;
        }
        deduped += BigInt(group.deduped);
    }
    if (CATEGORIES.some(category => sum[category].known > MAX_SAFE) || deduped > MAX_SAFE) {
        problems.push("跨根工单合计超出安全整数范围，合计按未知展示");
    }
    const rowIncomplete = groups.some(group => CATEGORIES.some(category =>
        [...group.rows[category].values()].some(row => row.unknown > 0 || row.incomplete)));
    if (rowIncomplete) problems.push("部分行含未知笔数或未验证明细，已知小计只是已知部分");
    const batchSound = problems.length === 0 && groups.every(groupSound);

    const lines = [
        "# SH-20 · 批次 Token 只读核对",
        "",
        `- 项目：\`${cellText(args.project)}\``,
        `- 请求工单：${mapping.length} 个；归并后根工单：${groups.length} 个`,
        "- 账本口径：沿用本机 Hub 只读用量账本；执行与调度分列，回执与复核分片按账本去重，不重复加总",
        `- 报告状态：${problems.length === 0 && groups.every(groupSound) ? "完整" : "不完整"}`,
        "",
        "## 工单归并",
        "",
        "| 请求工单 | 归入根工单 | 关系 |",
        "| --- | --- | --- |"
    ];
    for (const item of mapping) {
        const relation = item.broken ? "关联不完整" : item.ticket === item.root ? "根工单" : "关联修订单";
        lines.push(`| ${cellText(item.ticket)} | ${cellText(item.root)} | ${relation} |`);
    }
    lines.push("");
    for (const category of CATEGORIES) lines.push(...renderTable(CATEGORY_TITLE[category], groups, category, batchSound));

    const total = category => {
        const item = sum[category];
        // 整批完整时该类别确实没有任何记录，与分表空行一致写 0；未完整时不区分有无记录，一律不报确定的 0。
        if (item.counted === 0) return batchSound ? "0" : "未知";
        if (!batchSound && item.known === 0n) return "未知";
        return format(item.known);
    };
    const unknownText = category => (!batchSound && sum[category].unknown === 0 ? "未知" : String(sum[category].unknown));
    lines.push("## 合计（仅已知部分）", "",
        `- 合计状态：${batchSound ? "完整" : "不完整（存在未加载、未知或未验证明细）"}`,
        `- 执行已知小计：${total("execution")}；执行未知笔数：${unknownText("execution")}`,
        `- 调度已知小计：${total("scheduling")}；调度未知笔数：${unknownText("scheduling")}`,
        `- 账本已去重合并笔数：${!batchSound && deduped === 0n ? "未知" : deduped <= MAX_SAFE ? deduped.toString() : "未知"}`, "");

    lines.push("## 说明与限制", "",
        "- 已知小计只汇总账本中状态为已知且数值合法的条目；未知、缺字段、部分记录与未验证明细不计入，也不显示为 0。",
        "- 只要该行、所属根工单或整批存在未知笔数、未加载记录、字段缺失或未验证明细，已知小计、缓存列与未知笔数都不显示为确定的 0，状态一律为「不完整」；该行自身已核实的非零缓存读取仍照常列出。",
        "- 「已含缓存读取」只统计「输入已含缓存」且细分可信的条目；该口径下缓存读取已包含在已知小计内，不再另加。该行已知小计中另混有细分不可信的条目时，只把该行缓存列按「未知」展示。",
        "- 「不适用」表示该行没有「输入已含缓存」条目，不代表缓存读取为 0；仅在整批完整时显示，否则显示「未知」。",
        "- 行状态反映该行、所属根工单与整批的完整性；报告状态为「不完整」时，任何一行都不能单独当作完整结论。",
        "- 报告状态为「不完整」时，本报告不能作为完整用量结论；不得据此推断供应商实际扣费。",
        "- 本报告只读本机 Hub，未写盘、未读数据库、未启动模型、未调用任何写接口。");
    for (const problem of problems) lines.push(`- 未验证项：${problem}`);
    lines.push("");
    return lines.join("\n");
}

async function main() {
    const args = parseArgs(process.argv.slice(2));
    if (args.help) {
        console.log(["# SH-20 · 批次 Token 只读核对", "", "## 用法", "", "```", USAGE, "```", ""].join("\n"));
        return;
    }
    const ctx = identity();
    const problems = [];

    const enabled = await getJson(ctx, "/api/external/enabled");
    if (!isPlainObject(enabled) || enabled.enabled !== true) stop("本机 Hub 外部执行未启用，无法读取账本");
    const projects = await getJson(ctx, "/api/external/projects");
    if (!Array.isArray(projects)) stop("项目列表结构不符");
    if (!projects.some(item => isPlainObject(item) && item.projectId === args.project)) {
        stop("本机 Hub 未授权该项目，无法核对");
    }

    const runs = await getJson(ctx, `/api/external/projects/${encodeURIComponent(args.project)}/runs`);
    if (!Array.isArray(runs)) stop("工单列表结构不符");
    const parentOf = new Map();
    let relationAnomaly = false;
    for (const run of runs) {
        if (!isPlainObject(run) || !isRunKey(run.runId)) stop("工单列表结构不符");
        if (run.projectId !== args.project) stop("工单列表包含其他项目的记录");
        if (parentOf.has(run.runId)) stop("工单列表出现重复工单标识");
        if (!Object.hasOwn(run, "parentRunId")) {
            // 未声明上级：按根工单处理；是否真为根工单由整组汇总侧的关联字段交叉核对。
            parentOf.set(run.runId, "");
            continue;
        }
        const parent = run.parentRunId;
        if (parent === null) {
            parentOf.set(run.runId, "");
        } else if (typeof parent !== "string") {
            // 协议异常值不得静默当成根工单：记为关系异常并按关系不完整处理。
            parentOf.set(run.runId, null);
            relationAnomaly = true;
        } else {
            parentOf.set(run.runId, parent.trim());
        }
    }
    if (relationAnomaly) problems.push("工单列表的关联字段类型异常，根工单判定不完整");

    const mapping = [];
    const rootOrder = [];
    for (const ticket of args.tickets) {
        if (!parentOf.has(ticket)) stop("指定的工单不属于该项目");
        const {root, broken} = resolveRoot(parentOf, ticket);
        if (broken) problems.push("部分工单的上下级关系缺失或损坏，根工单判定不完整");
        if (!mapping.some(item => item.ticket === ticket)) mapping.push({ticket, root, broken});
        if (!rootOrder.includes(root)) rootOrder.push(root);
    }

    const groupIds = new Set();
    const groups = [];
    for (const root of rootOrder) {
        const group = await loadGroup(ctx, args.project, root, groupIds);
        // 用户明确请求的工单必须真的并入该根工单账本，否则就是静默漏算。
        const requested = mapping.filter(item => item.root === root).map(item => item.ticket);
        if (requested.some(id => !group.localIds.has(id))) {
            group.problems.push("部分请求工单未并入该根工单账本，用量可能漏算");
        }
        // 列表中该根工单的全部已知后代（含直接关联修订单）都必须并入账本；未并入即可能静默漏算。
        const levels = descendants(parentOf, root);
        if ([...levels.entries()].some(([id]) => !group.localIds.has(id))) {
            group.problems.push("存在关联工单未并入该根工单账本");
        }
        group.structural = relationAnomaly || mapping.some(item => item.root === root && item.broken);
        for (const problem of group.problems) problems.push(`根工单 ${root}：${problem}`);
        groups.push(group);
    }

    console.log(render(args, groups, mapping, [...new Set(problems)]));
}

try {
    await main();
} catch (error) {
    // 系统与解析错误可能带本机路径、正文或原始输出，只输出固定文案并以非零退出。
    const reason = error?.sh === true ? error.message : "报告生成失败（内部错误，未输出任何用量结论）";
    console.log(["# SH-20 · 批次 Token 只读核对", "", "- 状态：失败（未生成任何用量结论）", `- 原因：${reason}`, ""].join("\n"));
    process.exitCode = 1;
}
