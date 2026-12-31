package dev.sayhi.agent.hub.bot;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * SH-10 群内工单进度查询的独立配置。
 *
 * <p>只有两个键：独立开关（默认关闭）与可信工作台固定入口（默认空）。入口只来自本机启动期读取的配置，
 * 绝不从消息体、事件字段、HTTP Host 或任何来信地址推导。
 */
@Component
@ConditionalOnProperty(name = "sayhi.hub.feishu.enabled", havingValue = "true")
class FeishuTicketProgressConfig {

    private final boolean enabled;
    private final String workbenchUrl;

    FeishuTicketProgressConfig(
            @Value("${sayhi.hub.feishu.ticket-progress.enabled:false}") boolean enabled,
            @Value("${sayhi.hub.feishu.ticket-progress.workbench-url:}") String workbenchUrl) {
        this.enabled = enabled;
        this.workbenchUrl = workbenchUrl == null ? "" : workbenchUrl.trim();
    }

    /** 独立开关，默认关闭；关闭时本功能不查询 Hub。 */
    boolean enabled() {
        return enabled;
    }

    /** 可信外部工作台的固定 HTTPS 入口（须带完整公共域名）；为空或不符合形式表示不提供任何链接。 */
    String workbenchUrl() {
        return workbenchUrl;
    }
}
