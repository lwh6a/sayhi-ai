// 只读工作台投影：复用交付报告的证据核对，只输出稳定英文字段与已核验的公开内容。
// 鉴权与 Web/飞书权限控制由调用方负责。本模块不读凭据、不联网、不写文件、不执行聊天内容。
// 只取成功且与交接历史一致的最终公开回复。仍按项目资料保护，不直接转发到任意外部会话。
import {collectEvidence} from "./handoff-delivery.mjs";
import {join} from "node:path";
import {read} from "./handoff-chain.mjs";
import {hash} from "./handoff-release.mjs";

const REVIEW_ID = /^[a-f0-9]{64}$/;
// 报告里的占位文案在工作台统一归一为 null，未知不补零、不假装成功。
const model = value => (value === "—" || value === "未记录" ? null : value);

// 公开答复也可能复述本机路径或疑似凭据。整条暂缓展示，保留原始回执供本机核查。
function publicReply(text) {
    if (!text) return null;
    const secret = /\b(?:bearer\s+\S{8,}|(?:sk-|ghp_|github_pat_|xox[abp]-|AKIA|LTAI|AKID|eyJ)[\w.-]{12,})|PRIVATE KEY-----/i;
    const assignment = /(?:token|secret|password|api[_-]?key)["']?\s*[:=]\s*["']?[^\s"',;]{6,}/i;
    const local = /(?:\/(?:Users|home|private|var|tmp|root|etc)\/|[A-Z]:\\|https?:\/\/[^/\s:@]+:[^/\s@]+@)/i;
    return secret.test(text) || assignment.test(text) || local.test(text) ? "此条发言需要在本机核对" : text;
}

const stageView = s => ({stage:s.name, status:s.state, model:model(s.model), tokens:s.tokens, body:publicReply(s.body)});

// 补丁摘要与路径只取自绑定核验通过的审查记录；未绑定时为 null，不按文件存在推定。
const reviewView = entry => ({
    reviewId:entry.key, status:entry.state,
    patchSha:entry.review?.patchSha ?? null, paths:entry.review?.paths ?? null,
    tokens:entry.tokens, model:model(entry.model), body:publicReply(entry.body),
    confirmed:entry.state === "confirmed" && entry.tokens !== null
});

export function renderBoard({requestId, jobDir, dataDir, reviewId}) {
    if (reviewId != null && (typeof reviewId !== "string" || !REVIEW_ID.test(reviewId))) {
        throw new Error("reviewId 须为 64 位小写十六进制");
    }
    let ev;
    try {
        ev = collectEvidence(requestId, jobDir, dataDir);
    } catch {
        throw new Error("无法核对本机交付记录，请检查作业编号、回执关联和数据目录");
    }
    // 未指定版本时默认展示已绑定构建的当前候选；没有则不推定任何审查。
    const wanted = reviewId ?? ev.release.build?.reviewId ?? null;
    const entry = wanted ? ev.reviews.find(item => item.key === wanted) : null;
    const review = wanted
        ? reviewView(entry ?? {key:wanted, review:null, state:"missing", tokens:null, model:"—", body:null})
        : null;
    if (review?.confirmed) {
        const receipt = read(join(jobDir, "critique-" + wanted + ".json"));
        review.critiqueSha = hash(receipt);
    }
    return {
        requestId:ev.requestId, runId:ev.id ?? null, jobSha:ev.jobSha, base:ev.base, stopped:ev.stopped,
        stages:ev.stages.map(stageView),
        review, reviews:ev.reviews.filter(item => item.review && item.state !== "missing").map(reviewView),
        build:ev.release.build, pushed:ev.release.pushed, pr:ev.release.pr,
        externalRecorded:typeof ev.external === "number" ? ev.external : null
    };
}
