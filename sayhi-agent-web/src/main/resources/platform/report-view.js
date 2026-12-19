"use strict";
async function showReport() {
    const path = location.hash.slice(1);
    if (!/^\/projects\/[A-Za-z0-9._~-]+\/api\/v1\/runs\/[a-f0-9-]{36}\/report\.html$/.test(path)) {
        throw new Error("无效的报告地址");
    }
    const response = await directHub.request(path);
    if (!response.ok) throw new Error("读取报告失败");
    const frame = document.querySelector("iframe");
    frame.srcdoc = await response.text();
    frame.hidden = false;
    document.querySelector("p").remove();
}
showReport().catch(e => document.querySelector("p").textContent = e.message);
