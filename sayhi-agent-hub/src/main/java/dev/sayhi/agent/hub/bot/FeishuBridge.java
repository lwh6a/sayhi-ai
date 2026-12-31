package dev.sayhi.agent.hub.bot;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.RunDetail;
import dev.sayhi.agent.api.RunStatus;
import dev.sayhi.agent.api.control.HubAccess.Source;
import dev.sayhi.agent.api.control.HubAccess.Subject;
import dev.sayhi.agent.bot.AgentBot;
import dev.sayhi.agent.bot.BotCommand;
import dev.sayhi.agent.bot.DevelopmentCommand;
import dev.sayhi.agent.bot.feishu.FeishuChannel;
import dev.sayhi.agent.bot.feishu.FeishuChannel.Incoming;
import dev.sayhi.agent.hub.control.HubAuthority;
import dev.sayhi.agent.hub.dao.RunRepository;
import dev.sayhi.agent.hub.manager.RunManager;
import dev.sayhi.agent.hub.report.RunReportWriter.CollabReport;
import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.worker.ProjectProperties;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "sayhi.hub.feishu.enabled", havingValue = "true")
public class FeishuBridge {
    private static final Logger log = LoggerFactory.getLogger(FeishuBridge.class);
    private final String scope;
    private final ProjectProperties project;
    private final String notifyChat;
    private final Set<String> chats;
    private final Set<String> users;
    private final JdbcTemplate db;
    private final AgentBot bot;
    private final RunRepository runs;
    private final RunManager manager;
    private final HubAuthority authority;
    private final FeishuChannel channel;
    private final FeishuDevelopment development;
    private final FeishuTicketProgress ticketProgress;
    private final TransactionTemplate transactions;
    private final boolean collabNotices;
    private final String web;
    private volatile boolean failed;
    private boolean waitingForBot;

    public FeishuBridge(ProjectProperties project, ObjectMapper json, JdbcTemplate db, AgentBot bot,
                         RunRepository runs, RunManager manager, HubAuthority authority, FeishuDevelopment development,
                         FeishuTicketProgress ticketProgress,
                         TransactionTemplate transactions,
                         @Value("${sayhi.hub.feishu.app-id}") String appId,
                         @Value("${sayhi.hub.feishu.app-secret}") String secret,
                         @Value("${sayhi.hub.feishu.notify-chat}") String notifyChat,
                         @Value("${sayhi.hub.feishu.chats}") Set<String> chats,
                         @Value("${sayhi.hub.feishu.users}") Set<String> users,
                         @Value("${sayhi.hub.feishu.collab-notices}") boolean collabNotices,
                         @Value("${server.port}") int port) {
        this.scope = ContentHash.sha256(project.projectId() + "|" + project.environment() + "|" + appId);
        this.project = project;
        this.notifyChat = notifyChat;
        this.collabNotices = collabNotices;
        this.web = authority.managed() ? authority.projectPage() : "http://127.0.0.1:" + port + "/";
        this.chats = chats;
        this.users = users;
        this.db = db;
        this.bot = bot;
        this.runs = runs;
        this.manager = manager;
        this.authority = authority;
        this.development = development;
        this.ticketProgress = ticketProgress;
        this.transactions = transactions;
        this.channel = appId.isBlank() || secret.isBlank() ? null : new FeishuChannel(appId, secret, json, this::receive);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void connect() {
        if (channel == null) {
            log.warn("飞书应用凭据不完整，已跳过连接。请在本机配置后重启 Hub");
            return;
        }
        Thread.startVirtualThread(() -> {
            try {
                channel.connect();
                log.info("飞书长连接已建立，可以保存事件订阅并发布应用");
                identifyBot();
            } catch (Exception e) {
                failed = true;
                channel.close();
                log.warn("无法连接飞书，请检查自建应用、凭据和网络并重启 Hub。错误类型 {}", e.getClass().getSimpleName());
            }
        });
    }

    @Scheduled(initialDelay = 15000, fixedDelay = 15000)
    public synchronized void identifyBot() {
        if (!"WAITING_BOT".equals(state())) return;
        try {
            channel.identify();
            log.info("已确认飞书机器人身份，状态 {}", state());
        } catch (Exception e) {
            if (!waitingForBot) log.warn("请确认已启用机器人能力并发布应用，Hub 将自动重试身份查询");
            waitingForBot = true;
        }
    }

    @PreDestroy
    public void close() {
        if (channel != null) channel.close();
    }

    public String state() {
        if (channel == null || failed) return "ERROR";
        if ("CONNECTED".equals(channel.state()) && (chats.isEmpty() || users.isEmpty())) return "BINDING";
        return channel.state();
    }

    private void receive(Incoming message) {
        if ("/绑定信息".equals(message.text())) {
            log.info("飞书绑定参考，群 ID {}，发送者 Open ID {}", message.chat(), message.sender());
            return;
        }
        if (!chats.contains(message.chat()) || !users.contains(message.sender())) return;
        String text = message.text();
        boolean invalid = text.length() > 12000 || !text.equals(SecretRedactor.redact(text));
        try {
            db.update("""
                    INSERT INTO hub_feishu_message(scope_key,message_id,root_id,chat_id,sender_id,content,delivery,notice)
                    VALUES(?,?,?,?,?,?,?,?)
                    """, scope, message.id(), message.root(), message.chat(), message.sender(), invalid ? null : text,
                    invalid ? "SENDING" : "NEW", invalid ? "消息过长或含疑似凭据，请先精简和脱敏。" : null);
        } catch (DuplicateKeyException ignored) {
            // 飞书重投同一消息时，沿用已保存的处理进度。
        }
    }

    private record Item(long seq, Incoming message, String run, String notice, int sent, int attempts, String delivery) {}

    // 长连接回调只落库。授权、讨论和消息发送都在回调以外执行。
    @Scheduled(initialDelay = 2000, fixedDelay = 800)
    public void dispatch() {
        if (!"CONNECTED".equals(state())) return;
        // 开发回执发完后，只有新版本、新状态或仍在生成的 Pi 发言需要处理。
        // 等待审批和 PR 的旧任务不占用投递名额，也不会反复请求平台鉴权。
        var items = db.query("""
                SELECT m.* FROM hub_feishu_message m
                LEFT JOIN hub_development d ON m.delivery='DEVELOP' AND d.run_id=m.run_id
                LEFT JOIN agent_run r ON r.run_id=d.run_id
                WHERE m.scope_key=? AND m.delivery IN ('NEW','SENDING','DEVELOP','DEV_REPLY') AND m.next_at<=?
                  AND (d.run_id IS NULL OR m.notice IS NULL OR r.status='RUNNING'
                       OR m.notice NOT LIKE CONCAT(d.revision, ':', r.status, ':%'))
                ORDER BY m.next_at, m.seq LIMIT 2
                """, (rs, n) -> new Item(rs.getLong("seq"),
                new Incoming(rs.getString("message_id"), rs.getString("root_id"), rs.getString("chat_id"),
                        rs.getString("sender_id"), rs.getString("content")),
                rs.getString("run_id"), rs.getString("notice"), rs.getInt("step_sent"), rs.getInt("attempts"),
                rs.getString("delivery")),
                scope, System.currentTimeMillis());
        for (var item : items) dispatch(item);
    }

    private void dispatch(Item item) {
        if (!chats.contains(item.message().chat()) || !users.contains(item.message().sender())) {
            finish(item, "STOPPED");
            return;
        }
        try {
            // SH-10 只读工单进度查询：群与成员授权沿用上面的原有判定；不属于本命令形态的消息完全按原行为处理。
            String progress = ticketProgress.reply(item.message().text());
            if (progress != null) {
                notice(item, progress);
                return;
            }
            if (item.message().text() != null) submit(item);
            else if ("DEVELOP".equals(item.delivery()) || "DEV_REPLY".equals(item.delivery())) deliverDevelopment(item);
            else deliver(item);
        } catch (Exception e) {
            if (item.attempts() >= 4) {
                finish(item, "STOPPED");
                log.warn("飞书消息 {} 已停止重试，任务结果仍可在 Hub 查看", item.seq());
            } else {
                db.update("UPDATE hub_feishu_message SET attempts=attempts+1,next_at=? WHERE seq=?",
                        System.currentTimeMillis() + (2000L << item.attempts()), item.seq());
                log.warn("飞书消息 {} 暂时未完成，错误类型 {}", item.seq(), e.getClass().getSimpleName());
            }
        }
    }

    private void submit(Item item) {
        var message = item.message();
        var develop = DevelopmentCommand.parse(message.text());
        if (develop != null) {
            developmentCommand(item, develop);
            return;
        }
        var command = BotCommand.parse(message.text());
        var subject = new Subject(Source.FEISHU, message.sender());
        String requestId = "fs-" + ContentHash.sha256(scope + "|" + message.id());
        try {
            if (command.action() == BotCommand.Action.HELP) {
                notice(item, BotCommand.HELP);
                return;
            }
            String previous = previousRun(item);
            if (command.action() == BotCommand.Action.STATUS || command.action() == BotCommand.Action.SUMMARIZE) {
                if (previous == null) {
                    notice(item, "此话题尚无评审，请 @我并发送需求。");
                    return;
                }
                var run = runs.getRun(previous);
                authority.policy(subject, run.type(), run.role());
                if (command.action() == BotCommand.Action.SUMMARIZE) {
                    manager.requestSummary(previous, subject.actor());
                    notice(item, "已请求提前汇总，将保留还未答复的问题。");
                } else {
                    notice(item, "任务 " + previous.substring(0, 8) + " · " + run.status() + " · 已记录 "
                            + run.steps().size() + " 步 · " + usageText(run));
                }
                return;
            }
            if (command.prompt().isBlank()) {
                notice(item, BotCommand.HELP);
                return;
            }
            String thread = previous == null ? null : runs.getRun(previous).threadId();
            if (thread != null && runs.requireThread(thread).closed()) thread = null;
            var accepted = bot.receive(requestId, thread, command, subject);
            String ack = accepted.status() == RunStatus.PENDING_APPROVAL ? "待平台审批" : "已受理";
            db.update("""
                    UPDATE hub_feishu_message SET delivery='SENDING',content=NULL,run_id=?,thread_id=?,
                        notice=?,attempts=0,next_at=? WHERE seq=?
                    """, accepted.runId(), accepted.threadId(), ack + " · " + accepted.runId().substring(0, 8),
                    System.currentTimeMillis(), item.seq());
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().is5xxServerError()) throw e;
            notice(item, "本次操作未执行。" + e.getReason());
        }
    }

    private String previousRun(Item item) {
        var message = item.message();
        String root = message.root() == null || message.root().isBlank() ? null : message.root();
        var previous = db.queryForList("""
                SELECT run_id FROM hub_feishu_message WHERE scope_key=? AND chat_id=? AND seq<?
                  AND run_id IS NOT NULL AND thread_id IS NOT NULL
                  AND (? IS NULL OR message_id=? OR root_id=?) ORDER BY seq DESC LIMIT 1
                """, String.class, scope, message.chat(), item.seq(), root, root, root);
        return previous.isEmpty() ? null : previous.getFirst();
    }

    private void notice(Item item, String text) {
        db.update("UPDATE hub_feishu_message SET delivery='SENDING',content=NULL,notice=?,attempts=0 WHERE seq=?",
                text, item.seq());
    }

    private void deliver(Item item) throws Exception {
        if (item.notice() != null) {
            channel.reply(item.message().id(), "notice", item.notice());
            if (item.run() == null) finish(item, "SENT");
            else advance(item, 0);
            return;
        }
        var run = runs.getRun(item.run());
        if (run.stopAt() == null && run.steps().size() > item.sent()) {
            var step = run.steps().get(item.sent());
            if (step.status() == RunStatus.SUCCEEDED) {
                String text = BotCommand.speech(step);
                int part = 0;
                for (int from = 0; from < text.length();) {
                    int end = Math.min(from + 3000, text.length());
                    if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                    channel.reply(item.message().id(), step.stepNo() + "-" + part++, text.substring(from, end));
                    from = end;
                }
                advance(item, step.stepNo());
                return;
            }
        }
        switch (run.status()) {
            case RUNNING, QUEUED, PENDING_APPROVAL, WAITING_USER -> advance(item, item.sent());
            case SUCCEEDED, FAILED, REJECTED, INTERRUPTED, CANCELLED -> {
                String status = switch (run.status()) {
                    case SUCCEEDED -> "已完成";
                    case REJECTED -> "审批未通过";
                    case CANCELLED -> run.stopAt() == null ? "任务已撤回" : "任务已停止";
                    default -> "未完成，请在 Hub 查看具体原因";
                };
                channel.reply(item.message().id(), "done", status + " · " + usageText(run));
                finish(item, "SENT");
            }
        }
    }

    private void advance(Item item, int sent) {
        db.update("""
                UPDATE hub_feishu_message SET notice=NULL,step_sent=?,attempts=0,next_at=? WHERE seq=?
                """, sent, System.currentTimeMillis() + 900L, item.seq());
    }

    private void finish(Item item, String state) {
        db.update("UPDATE hub_feishu_message SET delivery=?,notice=NULL,content=NULL WHERE seq=?", state, item.seq());
    }

    public String destination() {
        if (channel == null || notifyChat.isBlank() || !chats.contains(notifyChat) || users.isEmpty()) return null;
        return ContentHash.sha256(scope + "|" + notifyChat);
    }

    /** 仅发送显式开启通知的规则。配置变更后，旧任务不能投往新群。 */
    @Scheduled(initialDelay = 5000, fixedDelay = 3000)
    public void notifyResults() {
        if (!"CONNECTED".equals(state())) return;
        record Notification(String id, String name, String kind, String destination, int attempts) {}
        var queue = db.query("""
                SELECT t.* FROM hub_trigger_run t JOIN agent_run r ON r.run_id=t.run_id
                WHERE r.project_id=? AND r.environment=? AND t.delivery='PENDING' AND t.next_at<=?
                  AND r.status IN ('SUCCEEDED','FAILED','INTERRUPTED','REJECTED','CANCELLED')
                ORDER BY t.fired_at LIMIT 1
                """, (rs,n) -> new Notification(rs.getString("run_id"), rs.getString("routine_name"),
                rs.getString("trigger_kind"), rs.getString("destination"), rs.getInt("attempts")),
                project.projectId(), project.environment(), System.currentTimeMillis());
        if (queue.isEmpty()) return;
        var item = queue.getFirst();
        var run = runs.getRun(item.id());
        String delivery;
        if (!item.destination().equals(destination()) || run.status() == RunStatus.REJECTED
                || run.status() == RunStatus.CANCELLED) {
            delivery = "STOPPED";
        } else {
            String result = run.status() == RunStatus.SUCCEEDED ? bot.reply(item.id()).text()
                    : "任务未完成，请在 Hub 查看原因。";
            if (run.status() == RunStatus.SUCCEEDED && "HEARTBEAT".equals(item.kind())
                    && "HEARTBEAT_OK".equals(run.steps().getLast().answer().strip())) {
                delivery = "QUIET";
            } else {
                try {
                    if (result.length() > 3000) result = result.substring(0, 3000) + "…（请在 Hub 查看全文）";
                    channel.notifyGroup(notifyChat, item.id(), "【" + item.name() + "】\n" + result);
                    delivery = "SENT";
                } catch (Exception e) {
                    if (item.attempts() < 4) {
                        db.update("UPDATE hub_trigger_run SET attempts=attempts+1,next_at=? WHERE run_id=?",
                                System.currentTimeMillis() + (3000L << item.attempts()), item.id());
                        return;
                    }
                    delivery = "STOPPED";
                }
            }
        }
        db.update("UPDATE hub_trigger_run SET delivery=? WHERE run_id=? AND delivery='PENDING'", delivery, item.id());
    }

    @EventListener
    public void notifyCollaboration(CollabReport report) {
        if (!collabNotices || destination() == null || !"CONNECTED".equals(state())) return;
        if (db.queryForObject("SELECT COUNT(*) FROM hub_development WHERE run_id=?", Integer.class, report.runId()) > 0) return;
        String status = switch (report.status()) {
            case WAITING_USER -> "需要你确认，请在工作页补答或终止";
            case SUCCEEDED -> "已完成";
            case CANCELLED -> "已终止";
            default -> "未完成，请在工作页查看原因";
        };
        String text = "自主协作 " + report.runId().substring(0, 8) + " · " + status
                + "\n请在运行服务的电脑上打开 " + web + "#" + report.threadId() + "/" + report.runId();
        String key = report.runId() + "/" + report.status() + "/" + report.steps();
        Thread.startVirtualThread(() -> {
            try {
                channel.notifyGroup(notifyChat, UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString(), text);
            } catch (Exception e) {
                log.warn("协作任务 {} 通知未送达，记录已保留", report.runId());
            }
        });
    }

    private String usageText(RunDetail run) {
        String text = "本轮已记录 " + run.usage().getTotal() + " Token";
        if (run.getUnconfirmedSteps() > 0) text += " · " + run.getUnconfirmedSteps() + " 步用量未确认";
        if (run.runTokenLimit() > 0) text += " · 软上限 " + run.runTokenLimit();
        return text;
    }

    private void developmentCommand(Item item, DevelopmentCommand command) {
        if (command.action() == DevelopmentCommand.Action.HELP) {
            notice(item, DevelopmentCommand.HELP);
            return;
        }
        try {
            var user = development.access(item.message());
            if (command.action() == DevelopmentCommand.Action.SUBMIT) {
                development.submit(user, item.message(), command);
            } else {
                // 审批结果和待发送的回执一同落库。重启后只补发消息，不重复审批。
                transactions.executeWithoutResult(tx -> {
                    String reply = development.answer(user, command, web);
                    db.update("""
                            UPDATE hub_feishu_message SET delivery='DEV_REPLY',content=NULL,notice=?,attempts=0 WHERE seq=?
                            """, reply, item.seq());
                });
            }
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().is5xxServerError()) throw e;
            notice(item, switch (e.getStatusCode().value()) {
                case 403 -> "请核对本群开发权限、审批人和项目绑定。";
                case 404 -> "本群没有唯一匹配的开发任务，请核对完整编号。";
                case 409 -> "请核对本机开发配置、任务进度和完整审查版本。";
                case 429 -> "项目用量已达到上限。";
                default -> "请核对命令、需求长度与审批备注，发送 /开发帮助 查看格式。";
            });
        }
    }

    private void deliverDevelopment(Item item) throws Exception {
        try {
            var user = development.access(item.message());
            if ("DEV_REPLY".equals(item.delivery())) {
                deliver(item);
                return;
            }
            var reply = development.next(user, item.run(), item.sent(), item.notice(), web);
            if (reply.text() != null) channel.reply(item.message().id(), reply.part(), reply.text());
            if (reply.done()) {
                finish(item, "SENT");
                return;
            }
            db.update("""
                    UPDATE hub_feishu_message SET notice=?,step_sent=?,attempts=0,next_at=? WHERE seq=?
                    """, reply.marker(), reply.sent(), System.currentTimeMillis() + reply.delay(), item.seq());
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().is5xxServerError()) throw e;
            // 权限被撤销或原任务不可达时停止这条消息，避免恢复授权后意外补发旧内容。
            finish(item, "STOPPED");
        }
    }
}
