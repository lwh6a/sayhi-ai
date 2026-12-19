package dev.sayhi.agent.hub.bot;

import com.fasterxml.jackson.databind.JsonNode;
import dev.sayhi.agent.bot.DevelopmentCommand;
import dev.sayhi.agent.bot.feishu.FeishuChannel.Incoming;
import dev.sayhi.agent.hub.development.DevelopmentService;
import dev.sayhi.agent.hub.development.DevelopmentService.Detail;
import dev.sayhi.agent.hub.development.DevelopmentService.Operator;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 群里只提供本群发起的开发任务，以及经过筛选的公开发言摘要。 */
@Component
@ConditionalOnProperty(name = "sayhi.hub.feishu.enabled", havingValue = "true")
class FeishuDevelopment {
    private static final Map<String, String> ROLES = Map.of(
            "pm", "产品", "backend", "后端", "qa", "QA", "kun", "Kun", "claude", "设计复核", "implement", "实施");
    private static final Set<String> FINISHED = Set.of("REJECTED", "STOPPED", "MERGED", "CLOSED");
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)(/(Users|home|private|tmp|root|var|etc)/|[a-z]:\\\\|https?://|"
            + "ghp_|github_pat_|xox[abp]-|(?:AKIA|LTAI|AKID|eyJ|ou_|oc_)[\\w-]{10,}|"
            + "PRIVATE KEY-----|(?:token|secret|password|api[_-]?key)[\"']?\\s*[:=]\\s*\\S{6,}|"
            + "```|diff --git|@@ -\\d+)");

    record Reply(String part, String text, int sent, String marker, long delay, boolean done) {}
    private record Statement(String role, String body, Long tokens) {}

    private final DevelopmentService service;

    FeishuDevelopment(DevelopmentService service) {
        this.service = service;
    }

    Operator access(Incoming message) {
        return service.feishu(message.sender(), message.chat());
    }

    void submit(Operator user, Incoming message, DevelopmentCommand command) {
        service.submit(user, message.id(), command.argument());
    }

    String answer(Operator user, DevelopmentCommand command, String web) {
        var job = service.detail(user, command.task());
        String task = job.id().substring(0, 8);
        String result = switch (command.action()) {
            case PROGRESS -> progress(job);
            case DISCUSSION -> discussion(job, command.argument());
            case CHANGES -> changes(job);
            case PR -> pullRequest(job);
            case APPROVE, REJECT -> {
                service.decide(user, job.id(), command.action().name(), command.digest(), command.argument());
                yield command.action() == DevelopmentCommand.Action.APPROVE
                        ? "已记录本版批准，下一步核验差异并离线编译。推送和关联 PR 仍需管理员在 Web 确认。"
                        : "已记录驳回，本次开发结束。";
            }
            default -> throw new IllegalArgumentException("无此开发操作");
        };
        return "开发 " + task + " · " + result + link(job, web);
    }

    // 消息发送成功后才由 Bridge 更新游标。原始消息 ID 与 part 共同确定飞书回复 UUID。
    Reply next(Operator user, String id, int sent, String marker, String web) {
        var job = service.detail(user, id);
        String task = job.id().substring(0, 8);
        String prefix = "开发 " + task + " · ";
        String state = phase(job);
        String current = ContentHash.sha256(state + "|" + job.reviewId() + "|" + job.problem());
        if (marker == null) {
            String text = prefix + "已受理 · " + state + "\n@我 /开发进度 " + task + " 或 /开发讨论 " + task + link(job, web);
            return new Reply("accepted", text, 0, "DISCUSSION".equals(job.phase()) ? current : "accepted", 1000, false);
        }
        List<Statement> speeches = statements(job, true);
        if (sent < speeches.size()) {
            // 群内所有人都能看见回复。自动通知只发进度，显式查询才返回过滤后的发言节选。
            String text = prefix + label(speeches.get(sent)) + " · 已完成\n查看发言请 @我 /开发讨论 " + task;
            return new Reply("reply-" + sent, text, sent + 1, marker, 1100, false);
        }
        boolean done = FINISHED.contains(job.phase());
        // 只有已发完本轮发言才能推进版本。前缀供投递队列筛选，摘要避免相同状态重复通知。
        String cursor = job.revision() + ":" + job.status() + ":" + current;
        if (marker.endsWith(current)) return new Reply(null, null, sent, cursor, 2500, done);
        String body = job.problem() != null ? progress(job) : switch (job.phase()) {
            case "PENDING" -> "待审批代码，请 @我 /代码变更 " + task + " 核对本版文件和复核意见。";
            case "TRACKING", "CLOSED", "MERGED" -> pullRequest(job);
            default -> progress(job);
        };
        return new Reply("state-" + current, prefix + body + link(job, web), sent, cursor, 2500, done);
    }

    private List<Statement> statements(Detail job, boolean forDelivery) {
        List<Statement> result = new ArrayList<>();
        for (var speech : job.speeches()) {
            // 自动投递按步骤编号推进。主动查看时允许先读到已完成的并行答复。
            if ("SUCCEEDED".equals(speech.status())) {
                result.add(new Statement(ROLES.get(speech.role()), speech.body(), speech.tokens()));
            } else if (forDelivery) {
                break;
            }
        }
        for (JsonNode stage : job.board().path("stages")) {
            if (!"confirmed".equals(stage.path("status").asText())) break;
            result.add(statement(ROLES.get(stage.path("stage").asText()), stage));
        }
        return result;
    }

    private Statement statement(String role, JsonNode entry) {
        return new Statement(role, entry.path("body").asText(""), entry.hasNonNull("tokens") ? entry.get("tokens").asLong() : null);
    }

    private String format(Statement s, int limit) {
        String body = s.body();
        if (body == null || body.isBlank() || PRIVATE.matcher(body).find() || !SecretRedactor.redact(body).equals(body)) {
            body = "本条内容请在工作台查看";
        } else {
            body = truncate(body.replaceAll("\\s+", " ").strip(), limit);
        }
        return label(s) + "\n" + body;
    }

    private String truncate(String text, int size) {
        if (text.length() <= size) return text;
        if (Character.isHighSurrogate(text.charAt(size - 1))) size--;
        return text.substring(0, size) + "…";
    }

    private String discussion(Detail job, String role) {
        boolean all = role == null || role.isBlank();
        if (!all && !ROLES.containsValue(role) && !"补丁复核".equals(role)) {
            return "可选角色为产品、后端、QA、Kun、设计复核、实施、补丁复核。";
        }
        var rows = statements(job, false);
        var review = job.board().path("review");
        if (review.path("confirmed").asBoolean()) rows.add(statement("补丁复核", review));
        var chosen = rows.stream().filter(s -> all || role.equals(s.role())).toList();
        if (chosen.isEmpty()) return "暂时没有已完成的对应发言。";
        int limit = Math.min(1050, 2200 / chosen.size());
        StringBuilder body = new StringBuilder("公开讨论摘要");
        for (Statement row : chosen) body.append("\n\n").append(format(row, limit));
        return truncate(body.toString(), 2700);
    }

    private String progress(Detail job) {
        StringBuilder text = new StringBuilder(phase(job));
        long total = 0;
        boolean known = false;
        for (var speech : job.speeches()) {
            if (speech.tokens() != null) {
                known = true;
                total += speech.tokens();
            }
        }
        text.append("\nPi 已结算 ").append(known ? total + " Token" : "待确认");
        var external = job.board().path("externalRecorded");
        text.append(" · 外部已记录 ").append(external.isIntegralNumber() ? external.asLong() + " Token" : "待确认");
        return text.toString();
    }

    private String phase(Detail job) {
        if (job.problem() != null) return "已暂停 · 请在工作台核对";
        return switch (job.phase()) {
            case "DISCUSSION" -> switch (job.status()) {
                case "PENDING_APPROVAL" -> "待平台批准本次讨论";
                case "WAITING_USER" -> "等待补答，请在工作台打开原始讨论";
                case "QUEUED" -> "等待角色讨论";
                case "SUCCEEDED" -> "三方讨论完成";
                case "REJECTED" -> "本次讨论未获批准";
                case "FAILED", "INTERRUPTED", "CANCELLED" -> "讨论已停止";
                default -> "产品、后端、QA 讨论";
            };
            case "ADOPT" -> "核对源码";
            case "KUN" -> "Kun 设计";
            case "CLAUDE" -> "Claude Code 复核设计";
            case "IMPLEMENT" -> "Claude Code 实施";
            case "REVIEW", "CRITIQUE" -> "整理候选并复核补丁";
            case "PENDING" -> "待审批代码";
            case "APPROVE" -> "核验批准版本并编译";
            case "BUILT" -> "候选编译完成，等待管理员在 Web 推送分支";
            case "PUBLISH" -> "推送候选分支";
            case "PUSHED" -> "候选分支已推送，等待管理员在 Web 关联 PR";
            case "PR", "SYNC" -> "核对 PR";
            case "TRACKING" -> "PR 进行中";
            case "MERGED" -> "PR 已合入";
            case "CLOSED" -> "PR 已关闭，未合入";
            case "REJECTED" -> "本版代码已驳回";
            default -> "任务已停止，请在工作台核对";
        };
    }

    private String changes(Detail job) {
        var review = job.board().path("review");
        if (!review.hasNonNull("patchSha")) return phase(job) + "，暂无可核对的代码版本。";
        var paths = review.path("paths");
        StringBuilder text = new StringBuilder(phase(job)).append(" · ").append(paths.size()).append(" 个文件");
        for (JsonNode path : paths) {
            String name = path.asText();
            if (name.startsWith("/") || PRIVATE.matcher(name).find()
                    || !SecretRedactor.redact(name).equals(name) || text.length() + name.length() > 1100) {
                text.append("\n其余文件见工作台");
                break;
            }
            text.append("\n").append(name);
        }
        text.append("\n审查版本 ").append(job.reviewId());
        if ("PENDING".equals(job.phase()) && review.path("confirmed").asBoolean()) {
            text.append("\n").append(format(statement("补丁复核", review), 430));
            text.append("\n请先在工作台查看完整差异。审批人可发送 /批准代码 ")
                    .append(job.id(), 0, 8).append(" ").append(job.reviewId())
                    .append("\n或 /驳回代码 编号 完整审查版本 原因");
        }
        return text.toString();
    }

    private String pullRequest(Detail job) {
        JsonNode pr = job.board().path("pr");
        if (!pr.hasNonNull("number")) return phase(job) + "，尚未关联 PR。";
        String result = phase(job) + "\n#" + pr.get("number").asInt() + " " + pr.path("url").asText();
        if (!pr.hasNonNull("checkedAt")) return result + "\n状态待核对";
        var checked = java.time.Instant.parse(pr.path("checkedAt").asText()).atZone(java.time.ZoneId.of("Asia/Shanghai"));
        return result + "\n上次核对 " + checked.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                + " 北京时间 · " + pr.path("status").asText();
    }

    private String link(Detail job, String web) {
        return "\n本机工作台 " + web + "?development=" + job.id();
    }

    private String label(Statement s) {
        return s.role() + " · " + (s.tokens() == null ? "用量未确认" : s.tokens() + " Token");
    }
}
