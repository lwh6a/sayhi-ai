"use strict";
// 仅在当前页面内保留短期凭据。Platform 只看到 access 请求，业务请求直接访问 Hub。
const directHub = (() => {
    const routes = new Map();
    const projectApi = /^(\/projects\/[^/]+)(\/api\/v1\/.+)$/;

    async function routeFor(project) {
        const cached = routes.get(project);
        if (cached && cached.grant.expiresAt > Date.now() + 5000) return cached;
        const response = await fetch(project + "/access", {method:"POST", redirect:"error"});
        if (response.status === 401) {
            location.replace("/");
            throw new Error("请重新登录管理平台");
        }
        const route = await response.json();
        if (!response.ok) throw new Error(route.detail || "无法获取项目授权");
        if (route.projectKey !== decodeURIComponent(project.slice("/projects/".length))
                || !Number.isInteger(route.port) || !route.grant.token) throw new Error("项目地址无效");
        routes.set(project, route);
        return route;
    }

    async function request(path, options = {}) {
        const match = path.match(projectApi);
        if (!match || /^\/api\/v1\/runs\/[^/]+\/decision$/.test(match[2])) return fetch(path, options);
        const [,project, resource] = match;
        const route = await routeFor(project);
        const headers = new Headers(options.headers);
        headers.set("Authorization", "Bearer " + route.grant.token);
        headers.set("X-SayHi-Project", route.projectKey);
        const response = await fetch("http://127.0.0.1:" + route.port + resource,
            {...options, headers, credentials:"omit", redirect:"error", referrerPolicy:"no-referrer"});
        if (response.status === 401) routes.delete(project);
        return response;
    }

    function file(link, path, filename) {
        if (!projectApi.test(path)) {
            link.href = path;
            return;
        }
        if (path.endsWith("/report.html")) {
            link.href = "/report-view.html#" + path;
            return;
        }
        link.href = "#";
        link.onclick = async event => {
            event.preventDefault();
            const viewer = filename ? null : window.open("about:blank", "_blank");
            if (viewer) viewer.opener = null;
            try {
                const response = await request(path);
                if (!response.ok) throw new Error("无法读取文件，请重新获取授权");
                if (viewer) {
                    const pre = viewer.document.createElement("pre");
                    pre.textContent = await response.text();
                    viewer.document.body.append(pre);
                    return;
                }
                const url = URL.createObjectURL(await response.blob());
                const download = document.createElement("a");
                download.href = url;
                download.download = filename || "attachment.txt";
                download.click();
                setTimeout(() => URL.revokeObjectURL(url), 30000);
            } catch (e) {
                if (viewer) viewer.close();
                error(e.message);
            }
        };
    }
    return {request, file, clear:() => routes.clear()};
})();
