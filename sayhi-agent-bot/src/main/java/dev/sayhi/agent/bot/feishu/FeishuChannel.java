package dev.sayhi.agent.bot.feishu;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.core.token.AccessTokenType;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 一个飞书自建应用对应一个 Hub。回调只接收本应用被点名的群消息。 */
public final class FeishuChannel implements AutoCloseable {
    public record Incoming(String id, String root, String chat, String sender, String text) {}

    private final String appId;
    private final ObjectMapper json;
    private final Client api;
    private final com.lark.oapi.ws.Client socket;
    private volatile String botId;
    private volatile String state = "CONNECTING";

    public FeishuChannel(String appId, String secret, ObjectMapper json, Consumer<Incoming> receive) {
        this.appId = appId;
        this.json = json;
        this.api = Client.newBuilder(appId, secret).requestTimeout(10, TimeUnit.SECONDS).build();
        var dispatcher = EventDispatcher.newBuilder("", "")
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) throws Exception {
                        Incoming message = parse(event);
                        if (message != null) receive.accept(message);
                    }
                }).build();
        socket = new com.lark.oapi.ws.Client.Builder(appId, secret).eventHandler(dispatcher)
                .onReconnecting(() -> state = "RECONNECTING")
                .onReconnected(() -> state = botId == null ? "WAITING_BOT" : "CONNECTED").build();
    }

    public void connect() throws Exception {
        // 首次配置事件订阅时，飞书要求先建立长连接。机器人能力可能要等版本发布后才可查询。
        socket.start();
        socket.awaitReady(15000);
        state = "WAITING_BOT";
    }

    public void identify() throws Exception {
        var response = api.get("/open-apis/bot/v3/info", null, AccessTokenType.Tenant);
        var data = json.readTree(response.getBody());
        String id = data.path("bot").path("open_id").asText("");
        if (response.getStatusCode() != 200 || data.path("code").asInt(-1) != 0 || id.isBlank()) {
            throw new IOException("无法确认飞书机器人身份");
        }
        botId = id;
        state = "CONNECTED";
    }

    public String state() {
        return state;
    }

    private Incoming parse(P2MessageReceiveV1 event) throws IOException {
        if (botId == null || event.getHeader() == null || !appId.equals(event.getHeader().getAppId()) || event.getEvent() == null
                || event.getTenantKey() == null || event.getTenantKey().isBlank()) return null;
        var sender = event.getEvent().getSender();
        EventMessage message = event.getEvent().getMessage();
        if (sender == null || sender.getSenderId() == null || message == null || !"user".equals(sender.getSenderType())
                || !"group".equals(message.getChatType()) || message.getMessageId() == null || message.getChatId() == null
                || !event.getTenantKey().equals(sender.getTenantKey()) || message.getMentions() == null) return null;
        String senderId = sender.getSenderId().getOpenId();
        if (senderId == null || senderId.isBlank()) return null;
        for (var mention : message.getMentions()) {
            if (mention.getId() == null || !botId.equals(mention.getId().getOpenId())) continue;
            String text = switch (message.getMessageType()) {
                case "text" -> json.readTree(message.getContent()).path("text").asText();
                case "post" -> richText(json.readTree(message.getContent()));
                default -> "";
            };
            if (mention.getKey() != null) text = text.replace(mention.getKey(), "");
            return new Incoming(message.getMessageId(), message.getRootId(), message.getChatId(), senderId, text.strip());
        }
        return null;
    }

    private String richText(JsonNode post) {
        var text = new StringBuilder(post.path("title").asText());
        for (var paragraph : post.path("content")) {
            text.append('\n');
            for (var item : paragraph) {
                if ("text".equals(item.path("tag").asText())) text.append(item.path("text").asText());
            }
        }
        return text.toString();
    }

    /** 每段使用可重现的 UUID。重试只重新发送已保存的消息，不重新调用模型。 */
    public void reply(String messageId, String part, String text) throws Exception {
        String uuid = UUID.nameUUIDFromBytes((messageId + "/" + part).getBytes(StandardCharsets.UTF_8)).toString();
        var body = ReplyMessageReqBody.newBuilder().msgType("text").content(content(text))
                .replyInThread(true).uuid(uuid).build();
        var reply = api.im().v1().message().reply(ReplyMessageReq.newBuilder()
                .messageId(messageId).replyMessageReqBody(body).build());
        if (!reply.success()) throw new IOException("飞书回复未送达，错误码 " + reply.getCode());
    }

    public void notifyGroup(String chat, String runId, String text) throws Exception {
        var body = CreateMessageReqBody.newBuilder().receiveId(chat).msgType("text")
                .content(content(text)).uuid(runId).build();
        var sent = api.im().v1().message().create(CreateMessageReq.newBuilder()
                .receiveIdType("chat_id").createMessageReqBody(body).build());
        if (!sent.success()) throw new IOException("飞书通知未送达，错误码 " + sent.getCode());
    }

    private String content(String text) throws IOException {
        return json.writeValueAsString(Map.of("text", text.replace("<at", "＜at").replace("@all", "＠all")));
    }

    @Override
    public void close() {
        state = "CLOSED";
        socket.close();
    }
}
