// 开发入口专用的 Hub 客户端：只走本机回环地址，只做提交、查询和停止；不重试、不自动审批、凭据不写盘。
import {UUID} from "./handoff-evidence.mjs";

const TIMEOUT_MS = 15000;
const TERMINAL = new Set(["SUCCEEDED", "FAILED", "INTERRUPTED", "CANCELLED", "REJECTED"]);
const isPort = value => Number.isInteger(value) && value >= 1024 && value <= 65535;

// 报错只带方法、路径和 HTTP 状态，不回显正文、凭据或命令。
async function call(port, path, {method = "GET", token, body, project} = {}) {
    const headers = {Accept: "application/json"};
    if (project) headers["X-SayHi-Project"] = project;
    if (token) headers.Authorization = `Bearer ${token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    let response;
    try {
        response = await fetch(`http://127.0.0.1:${port}${path}`, {
            method, headers, redirect: "error", signal: AbortSignal.timeout(TIMEOUT_MS),
            body: body === undefined ? undefined : JSON.stringify(body)
        });
    } catch (error) {
        throw new Error(`${method} ${path} 未完成：${error?.name === "TimeoutError" ? "超时" : "连接失败或重定向被拒"}`);
    }
    if (!response.ok) throw new Error(`${method} ${path} 返回 HTTP ${response.status}`);
    if (response.status === 204) return null;
    try {
        return await response.json();
    } catch {
        throw new Error(`${method} ${path} 的正文不是 JSON`);
    }
}

export function hubClient({mode, projectKey, hubPort, platformPort} = {}) {
    if (mode !== "standalone" && mode !== "managed") throw new Error("mode 只能是 standalone 或 managed");
    if (!/^[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,99}~[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,49}$/.test(projectKey)) {
        throw new Error("projectKey 无效");
    }
    if (!isPort(hubPort) || !isPort(platformPort)) throw new Error("端口须为 1024 到 65535 的整数");

    let grant = null;
    // 账户令牌只发给平台，Hub 只用平台签发的短期凭据；独立模式才读 SAYHI_HUB_TOKEN。
    async function hubToken() {
        if (mode === "standalone") return process.env.SAYHI_HUB_TOKEN || null;
        if (grant && grant.expiresAt > Date.now() + 5000) return grant.token;
        const route = await call(platformPort, `/projects/${encodeURIComponent(projectKey)}/access`,
            {method: "POST", token: process.env.SAYHI_PLATFORM_TOKEN || null});
        if (route?.projectKey !== projectKey || route?.port !== hubPort) throw new Error("平台返回的 Hub 地址与作业单不一致");
        if (typeof route.grant?.token !== "string" || !route.grant.token) throw new Error("平台未返回 Hub 访问凭据");
        if (Number.isSafeInteger(route.grant.expiresAt)) grant = {token: route.grant.token, expiresAt: route.grant.expiresAt};
        return route.grant.token;
    }

    const hub = async (path, options = {}) => call(hubPort, path, {...options, project: projectKey, token: await hubToken()});

    return {
        async submit(payload) {
            if (!payload || typeof payload !== "object" || Array.isArray(payload)) throw new Error("提交内容须为对象");
            const accepted = await hub("/api/v1/runs", {method: "POST", body: payload});
            if (typeof accepted?.runId !== "string" || !UUID.test(accepted.runId)) throw new Error("Hub 未返回有效的任务标识");
            return accepted;
        },

        async get(id) {
            if (typeof id !== "string" || !UUID.test(id)) throw new Error("任务标识须为 UUID");
            const run = await hub(`/api/v1/runs/${id}`);
            if (run?.runId !== id || run.projectId + "~" + run.environment !== projectKey) {
                throw new Error("返回的任务或项目与请求不符");
            }
            return run;
        },

        // 状态以调用方给定的 RunDetail 为准；终态不再请求，终止后的新状态由调用方再查询。
        async stop(run) {
            const id = run?.runId;
            if (typeof id !== "string" || !UUID.test(id)) throw new Error("任务标识须为 UUID");
            const status = run.status;
            if (typeof status !== "string") throw new Error("缺少任务状态");
            if (TERMINAL.has(status)) return {runId: id, status};
            const base = `/api/v1/runs/${id}`;
            if (status === "RUNNING") {
                if (typeof run.executionId !== "string" || !run.executionId) throw new Error("运行中的任务缺少 executionId");
                return hub(`${base}/stop`, {method: "POST", body: {executionId: run.executionId}});
            }
            if (status === "PENDING_APPROVAL" || status === "QUEUED") {
                const collab = run.collaboration;
                if (collab !== null && collab !== undefined && !Number.isInteger(collab.stateVersion)) {
                    throw new Error("协作状态缺少 stateVersion");
                }
                return hub(`${base}/cancel`, {
                    method: "POST",
                    body: {expectedStatus: status, expectedVersion: collab ? collab.stateVersion : null}
                });
            }
            if (status === "WAITING_USER") {
                const question = run.collaboration?.questions?.find(item => item?.status === "OPEN");
                if (typeof question?.questionId !== "string" || !question.questionId) throw new Error("等待答复的任务没有可终止的问题");
                await hub(`${base}/collab/terminate`, {method: "POST", body: {questionId: question.questionId}});
                return {runId: id, status:"CANCELLED"};
            }
            throw new Error(`不支持的任务状态：${status}`);
        }
    };
}
