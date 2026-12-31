// SH-14 · M4 中断用量只读核对（外部工单协议）
// 用法：node scripts/m4-usage-check.mjs <projectId> <runId> --attempt <attemptId> --db <计量数据库路径>
// 只读本机受控数据根内该工单清单与该次 M4 尝试的原生终态事件，并只读打开操作员显式指定的计量数据库。
// 不写任何文件、不启动客户端、不联网、不接受 session id 或任意 SQL；
// 输出不含绝对路径、原生会话、命令与用户数据，未知一律不写 0。
import {
    closeSync, constants, fstatSync, lstatSync, openSync,
    readFileSync, readSync, readdirSync, realpathSync
} from "node:fs";
import {homedir} from "node:os";
import {isAbsolute, join, relative, resolve, sep} from "node:path";

// 外部工单协议常量：与 sayhi-agent-cli/store.mts、cli.mts 的真实落盘一致。
const NAMESPACE = "external";
const AGENT = "mcode";
const SOURCE = "cli:mcode";
const DB_MODEL = "minimax/MiniMax-M4";
const ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/;
const SESSION = /^[A-Za-z0-9._:-]{1,128}$/;
const STAGE = /^[A-Za-z0-9._-]{1,32}$/;
const EVENT_FILE = /^[a-f0-9]{32}\.json$/;
const MAX_JSON_BYTES = 2 * 1024 * 1024;
const MAX_SAFE = BigInt(Number.MAX_SAFE_INTEGER);
const SQLITE_HEADER = Buffer.from("SQLite format 3\0", "ascii");
const DB_SIDECARS = ["-wal", "-shm", "-journal"];
// 终态模型只按精确白名单放行，不做子串判断：原生计量契约里的带前缀模型名，以及同一模型的回执写法；
// 其他任何写法一律失败，避免把别家或变体模型误绑到本单口径。
const RECEIPT_MODELS = new Set([DB_MODEL, "MiniMax-M4"]);
// 查询语句是工具内常量：只取已确认的十个字段，只按原生会话标识与模型过滤，不接受外部 SQL。
const QUERY = "SELECT id, session_id, model, turn_id, ts, input_tokens, output_tokens, reasoning_tokens,"
    + " cache_read_tokens, cache_write_tokens FROM local_runtime_token_usage WHERE session_id = ? AND model = ?";
const SUMMED = ["input_tokens", "output_tokens", "cache_read_tokens", "cache_write_tokens"];
const USAGE = "用法 node scripts/m4-usage-check.mjs <projectId> <runId> --attempt <attemptId> --db <计量数据库路径>";

// 自造错误带标记，便于外层只回显固定文案，不回显系统错误里的本机路径或原始输出。
function stop(text) {
    const error = new Error(text);
    error.sh = true;
    throw error;
}

function isPlainObject(value) {
    return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

function isInside(root, target) {
    const rel = relative(root, target);
    return rel !== "" && rel !== ".." && !rel.startsWith(".." + sep) && !isAbsolute(rel);
}

// 逐级检查受控根目录下的中间目录，任何一级为软链接或非目录即拒绝。
function requireChildDir(base, segments, missing) {
    let cursor = base;
    for (const seg of segments) {
        cursor = join(cursor, seg);
        const stat = lstatSync(cursor, {throwIfNoEntry:false});
        if (!stat || stat.isSymbolicLink() || !stat.isDirectory()) stop(missing);
    }
    let real;
    try {
        real = realpathSync(cursor);
    } catch {
        stop(missing);
    }
    if (real !== cursor || !isInside(base, real)) stop(missing);
    return cursor;
}

// 只按受控目录内的普通文件读取（不跟随符号链接、复核真实路径与 inode）；
// 解析失败只报固定文案，不回显记录内容或本机路径。
function readSafeJson(dir, name, realRoot, missing) {
    const file = join(dir, name);
    const stat = lstatSync(file, {throwIfNoEntry:false});
    if (!stat || stat.isSymbolicLink() || !stat.isFile() || stat.size > MAX_JSON_BYTES) {
        stop(missing);
    }
    let real;
    try {
        real = realpathSync(file);
    } catch {
        stop(missing);
    }
    if (real !== file || !isInside(realRoot, real)) {
        stop(missing);
    }
    let raw;
    let fd;
    try {
        fd = openSync(file, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0));
        const fdStat = fstatSync(fd);
        if (!fdStat.isFile() || fdStat.dev !== stat.dev || fdStat.ino !== stat.ino || fdStat.size > MAX_JSON_BYTES) {
            stop(missing);
        }
        raw = readFileSync(fd, "utf8");
    } catch {
        stop(missing);
    } finally {
        if (fd !== undefined) closeSync(fd);
    }
    let value;
    try {
        value = JSON.parse(raw);
    } catch {
        stop(missing);
    }
    if (!isPlainObject(value)) {
        stop(missing);
    }
    return value;
}

// 本机受控数据根与 CLI 存储层同一解析顺序：SAYHI_EXTERNAL_DIR → SAYHI_AGENT_HOME → ~/.sayhi-agent-cli。
function dataRoot() {
    const shared = process.env.SAYHI_EXTERNAL_DIR?.trim() || process.env.SAYHI_AGENT_HOME?.trim();
    const root = resolve(shared || join(homedir(), ".sayhi-agent-cli"));
    const stat = lstatSync(root, {throwIfNoEntry:false});
    if (!stat || stat.isSymbolicLink() || !stat.isDirectory()) stop("本机受控数据根不可用，无法核对");
    try {
        return realpathSync(root);
    } catch {
        stop("本机受控数据根不可用，无法核对");
    }
}

// 要求使用真实路径。仅比较文件的 inode 无法发现上层目录是软链接。
function resolveDbPath(rawPath) {
    if (typeof rawPath !== "string" || rawPath.trim() === "" || /[\u0000-\u001f\u007f]/.test(rawPath)) {
        stop(USAGE);
    }
    const trimmed = rawPath.trim();
    if (trimmed === ":memory:" || /^file:/i.test(trimmed)) {
        stop("指定的计量数据库须为本机普通文件");
    }
    const realDb = resolve(trimmed);
    const stat = lstatSync(realDb, {throwIfNoEntry:false});
    if (!stat || !stat.isFile()) {
        stop("指定的计量数据库须为本机普通文件");
    }
    if (realpathSync(realDb) !== realDb) {
        stop("计量数据库路径包含软链接或别名，请指定真实路径");
    }
    let fd;
    try {
        fd = openSync(realDb, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0));
        const fdStat = fstatSync(fd);
        if (!fdStat.isFile() || fdStat.dev !== stat.dev || fdStat.ino !== stat.ino) {
            stop("指定的计量数据库须为本机普通文件");
        }
        if (fdStat.size < SQLITE_HEADER.length) {
            stop("指定的计量数据库不是有效的 SQLite 3 文件");
        }
        const head = Buffer.alloc(SQLITE_HEADER.length);
        const bytes = readSync(fd, head, 0, SQLITE_HEADER.length, 0);
        if (bytes !== SQLITE_HEADER.length || !head.equals(SQLITE_HEADER)) {
            stop("指定的计量数据库不是有效的 SQLite 3 文件");
        }
    } catch (error) {
        if (error?.sh === true) throw error;
        stop("指定的计量数据库无法只读打开");
    } finally {
        if (fd !== undefined) closeSync(fd);
    }
    for (const suffix of DB_SIDECARS) {
        const sideStat = lstatSync(realDb + suffix, {throwIfNoEntry:false});
        if (sideStat && (sideStat.isSymbolicLink() || !sideStat.isFile())) {
            stop("指定的计量数据库关联文件不可信，拒绝打开");
        }
    }
    return realDb;
}

// 参数只认这四项受控输入，任何其他选项（含任何会话标识）一律拒绝。
function parseArgs(argv) {
    const [projectId, runId, ...rest] = argv;
    const flags = {attempt:null, db:null};
    if (rest.length !== 4) stop(USAGE);
    for (let i = 0; i < rest.length; i += 2) {
        const name = rest[i], value = rest[i + 1];
        if (name !== "--attempt" && name !== "--db") stop(USAGE);
        const key = name.slice(2);
        if (flags[key] !== null || typeof value !== "string") stop(USAGE);
        flags[key] = value;
    }
    if (!ID.test(projectId ?? "") || !ID.test(runId ?? "") || !ID.test(flags.attempt ?? "")) stop(USAGE);
    const db = resolveDbPath(flags.db);
    return {projectId, runId, attempt:flags.attempt, db};
}

// 工单清单必须真实属于所指定的项目与工单，命名空间须为 external，且中间目录均在受控数据根内。
function loadTicket(realRoot, projectId, runId) {
    const projectsDir = requireChildDir(realRoot, ["projects"], "未在本机受控数据根找到该项目记录，无法核对");
    const project = readSafeJson(projectsDir, `${projectId}.json`, realRoot, "未在本机受控数据根找到该项目记录，无法核对");
    if (project.projectId !== projectId) stop("项目记录与所指定项目不一致，无法核对");
    const runDir = requireChildDir(projectsDir, [projectId, "runs", runId], "未在本机受控数据根找到该工单清单，无法核对");
    const manifest = readSafeJson(runDir, "manifest.json", realRoot, "未在本机受控数据根找到该工单清单，无法核对");
    if (manifest.namespace !== NAMESPACE || manifest.projectId !== projectId || manifest.runId !== runId) {
        stop("工单清单不属于所指定的项目与工单，无法核对");
    }
    if (!isPlainObject(manifest.stages)) {
        stop("工单清单缺少有效的阶段记录，无法核对");
    }
    return {manifest, runDir};
}

// 只认该次尝试的真实原生终态事件；导入事件、Hook 事件与自由正文一律不充当凭证。
// 核对 eventId 与文件名、工单与阶段绑定、精确模型白名单；同一尝试当前阶段会话或来源矛盾不得误绑定，
// 历史尝试仍凭可信真实终态定位。
function bindTerminal(realRoot, runDir, manifest, projectId, runId, attempt) {
    const eventsDir = requireChildDir(runDir, ["events"], "该工单缺少事件目录，无法绑定会话");
    const found = [];
    for (const name of readdirSync(eventsDir)) {
        if (!name.toLowerCase().endsWith(".json")) continue;
        // CLI 和 Hub 都使用 32 位小写十六进制事件编号。其他 JSON 不可静默跳过或充当可信凭证。
        if (!EVENT_FILE.test(name)) stop("事件文件名不符合本机外部工单协议，已停止核对");
        const event = readSafeJson(eventsDir, name, realRoot, "工单事件文件损坏或不可信，无法核实终态证据");
        if (event.eventId !== name.slice(0, -5)) stop("工单事件标识与文件名不一致，已停止核对");
        if (event.namespace !== NAMESPACE || event.projectId !== projectId || event.runId !== runId) {
            stop("事件不属于所指定的项目与工单，已停止核对");
        }
        if (event.attemptId !== attempt) continue;
        if (event.type !== "terminal" || event.provenance !== "live") continue;
        if (event.agent !== AGENT || event.source !== SOURCE) {
            stop("该尝试的原生终态来源不是 M4，无法绑定会话");
        }
        found.push(event);
    }
    if (found.length === 0) stop("未找到该尝试编号对应的 M4 原生终态事件，无法绑定会话");
    if (found.length > 1) stop("该尝试编号出现多个原生终态事件，无法唯一绑定会话");
    const event = found[0];
    if (event.nativeSession !== true || typeof event.sessionId !== "string" || !SESSION.test(event.sessionId)) {
        stop("终态事件缺少可用的原生会话标识，无法绑定会话");
    }
    if (typeof event.model !== "string" || !RECEIPT_MODELS.has(event.model)) {
        stop("该尝试终态记录的模型不是允许的 M4 回执模型，无法按本单口径核对");
    }
    if (typeof event.stage !== "string" || !STAGE.test(event.stage)) {
        stop("终态事件缺少有效的阶段标识，无法绑定工单阶段");
    }
    if (!Object.hasOwn(manifest.stages, event.stage) || !isPlainObject(manifest.stages[event.stage])) {
        stop("终态事件阶段未在工单清单中登记，无法绑定会话");
    }
    for (const [stageName, state] of Object.entries(manifest.stages)) {
        if (stageName !== event.stage && isPlainObject(state) && state.attemptId === attempt) {
            stop("工单其他阶段绑定了同一尝试编号，阶段归属矛盾，无法绑定会话");
        }
    }
    const stageState = manifest.stages[event.stage];
    let current = null;
    if (stageState.attemptId === attempt) {
        if (stageState.client !== AGENT) {
            stop("工单当前阶段客户端来源与 M4 终态矛盾，无法绑定会话");
        }
        if (stageState.source !== undefined && stageState.source !== "" && stageState.source !== SOURCE) {
            stop("工单当前阶段来源与 M4 终态矛盾，无法绑定会话");
        }
        if (typeof stageState.sessionId !== "string") {
            stop("工单当前阶段会话字段无效，无法绑定会话");
        }
        const stageHasTerminal = stageState.status === "done"
            || (typeof stageState.terminal === "string" && stageState.terminal !== "");
        if ((stageState.sessionId !== "" || stageHasTerminal) && stageState.sessionId !== event.sessionId) {
            stop("工单当前阶段会话与终态事件矛盾，无法绑定会话");
        }
        if (stageState.model !== undefined && stageState.model !== "") {
            if (typeof stageState.model !== "string" || stageState.model !== event.model) {
                stop("工单当前阶段模型与终态事件矛盾，无法绑定会话");
            }
        }
        if (stageState.terminal !== undefined && stageState.terminal !== ""
            && typeof event.nativeId === "string" && event.nativeId !== ""
            && stageState.terminal !== event.nativeId) {
            stop("工单当前阶段终态标识与终态事件矛盾，无法绑定会话");
        }
        current = stageState;
    }
    return {event, stage:event.stage, current};
}

function count(value) {
    if (typeof value === "bigint") {
        return value >= 0n && value <= MAX_SAFE ? Number(value) : null;
    }
    return Number.isSafeInteger(value) && value >= 0 ? value : null;
}

function sumSafe(values) {
    let total = 0n;
    for (const value of values) {
        if (value === null) return null;
        total += BigInt(value);
        if (total > MAX_SAFE) return null;
    }
    return Number(total);
}

function formatCount(value) {
    return value === null ? "未知" : String(value);
}

function text(value, pattern) {
    return typeof value === "string" && pattern.test(value) ? value : "未知";
}

// 按原生调用记录 id 去重；多步共享 turn_id，不按 turn_id 去重；reasoning 不进入任何合计。
function collect(rows, sessionId) {
    const unique = new Map();
    for (const row of rows) {
        const id = row?.id;
        const validId = (typeof id === "string" && id.trim() !== "")
            || (typeof id === "number" && Number.isSafeInteger(id))
            || typeof id === "bigint";
        if (!validId) {
            stop("计量记录缺少原生调用标识，无法按记录去重");
        }
        if (row.session_id !== sessionId || row.model !== DB_MODEL) {
            stop("计量记录与已绑定会话或模型不一致，无法核实");
        }
        const key = `${typeof id}:${id}`;
        const seen = unique.get(key);
        if (seen) {
            if (Object.keys(row).some(field => !Object.is(seen[field], row[field]))) {
                stop("同一原生调用标识出现不一致记录，无法核实");
            }
            continue;
        }
        unique.set(key, row);
    }
    if (unique.size === 0) stop("未按该会话与模型匹配到本机计量记录，无法核实");
    return [...unique.values()];
}

function totals(rows) {
    const sums = {};
    for (const field of SUMMED) {
        sums[field] = sumSafe(rows.map(row => count(row[field])));
    }
    const knownSubtotal = sumSafe(SUMMED.map(field => sums[field]));
    return {sums, knownSubtotal};
}

async function main() {
    const {projectId, runId, attempt, db} = parseArgs(process.argv.slice(2));
    const root = dataRoot();
    const {manifest, runDir} = loadTicket(root, projectId, runId);
    const {event, stage, current} = bindTerminal(root, runDir, manifest, projectId, runId, attempt);

    // 缺失内置只读能力时直接失败，不降级为可写连接。
    let sqlite;
    try {
        sqlite = await import("node:sqlite");
    } catch {
        stop("当前 Node 不支持内置只读 SQLite，未降级为可写连接");
    }
    const handle = new sqlite.DatabaseSync(db, {readOnly:true});
    let rows;
    try {
        const query = handle.prepare(QUERY);
        // 保留 SQLite 的整型精度，由 count 统一把超出安全范围的计量标为未知。
        query.setReadBigInts(true);
        rows = query.all(event.sessionId, DB_MODEL);
    } finally {
        try {
            handle.close();
        } catch {
            // 保留查询阶段的原始错误，避免关闭异常覆盖。
        }
    }
    const records = collect(rows, event.sessionId);
    const {sums, knownSubtotal} = totals(records);

    // 只有终态明确 known=true 且总量可核实才标为已计入；known=false 时 total=0 只表示未知，不写 0。
    const tokens = isPlainObject(event.tokens) ? event.tokens : null;
    const reported = tokens && tokens.known === true ? count(tokens.total) : null;
    // CLI 在计量缺失时只写固定的 tokens.note。它不能解释进程为何中断，也不能直接输出自由文本。
    const usageIncomplete = tokens?.known === false && tokens.note === "usageIncomplete 未明确为 false";
    const counted = reported !== null;
    let compareLine;
    let gapLine;
    if (counted && knownSubtotal !== null) {
        if (reported === knownSubtotal) {
            compareLine = "完整核对：一致（已计入上报总量与本机已知小计相同）";
            gapLine = "计量缺口：0（已完整回执且与本机已知小计一致）";
        } else {
            compareLine = "完整核对：不一致（已计入上报总量与本机已知小计不同，两数分列不互替不相加）";
            gapLine = "计量缺口：未知（完整回执与本机已知小计不一致，无法单凭本机记录确认缺口）";
        }
    } else if (counted) {
        compareLine = "完整核对：未知（本机已知小计未知，无法比对）";
        gapLine = "计量缺口：未知";
    } else {
        compareLine = "完整核对：无法比对（未完整回执，仅另列本机已知小计）";
        gapLine = "计量缺口：未知";
    }
    const lines = [
        "SH-14 · M4 中断用量只读核对（外部工单协议；只读，未写任何文件）",
        `项目：${projectId.slice(0, 8)}　工单：${runId.slice(0, 8)}　尝试：${attempt.slice(0, 8)}　阶段：${stage}`,
        `客户端终态：终态标识=${text(event.nativeId, /^[A-Za-z0-9._-]{1,32}$/)}`
            + `　模型=${text(event.model, /^[A-Za-z0-9._/-]{1,64}$/)}`
            + `　原因码=${text(event.reasonCode, ID)}`,
        `工单阶段当前状态：${current ? text(current.status, ID) : "历史尝试（已非工单当前记录，状态未知）"}`,
        `上报口径：${counted ? "已计入" : "未完整回执"}${usageIncomplete ? "（usageIncomplete 未明确为 false）" : ""}`,
        counted
            ? `上报总量：${reported}（终态原样，已含缓存，不与本机原生记录相加）`
            : "上报总量：未知（未完整回执或无法核实，不写 0）",
        compareLine,
        gapLine,
        "本机原生记录（另列，未并入已上报总量，不重复相加）",
        `　本机已知小计（输入+输出+缓存读+缓存写）：${formatCount(knownSubtotal)}`,
        `　记录条数（按原生调用 id 去重）：${records.length}`,
        `　输入：${formatCount(sums.input_tokens)}　输出：${formatCount(sums.output_tokens)}`
            + `　缓存读：${formatCount(sums.cache_read_tokens)}　缓存写：${formatCount(sums.cache_write_tokens)}`,
        "　reasoning_tokens 不计入任何合计；多步共享 turn_id，未按 turn_id 去重",
        "边界：只读打开，不读消息、会话文稿、auth、raw 等字段；与工作台账本的实际对照由调度侧只读完成。"
    ];
    console.log(lines.join("\n"));
}

try {
    await main();
} catch (error) {
    // 系统和解析错误可能带本机路径或原始输出，只输出固定文案。
    const message = error?.sh === true ? error.message
        : "未能只读核对，请检查本机受控数据根、工单与事件完整性、计量数据库是否可只读打开。";
    process.stderr.write("无法核对 M4 用量：" + message + "\n");
    process.exitCode = 1;
}
