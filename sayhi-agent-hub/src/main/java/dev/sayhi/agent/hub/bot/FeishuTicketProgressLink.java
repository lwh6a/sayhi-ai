package dev.sayhi.agent.hub.bot;

import dev.sayhi.agent.tools.ContentHash;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * SH-10 可信工作台锚点构造器。
 *
 * <p>公式：已配置的固定入口（原文使用，不改写）+ 井号 + 原 runId 的 UTF-8 SHA-256 小写十六进制前 20 位。
 * 纯函数、零 IO、不触网。
 *
 * <p>入口只接受一条正面规则：部署者配置的、<b>带完整公共域名形式的 HTTPS 工作台</b>（如
 * {@code https://console.example.com}）。除此之外一律视为无可信入口，不产生任何链接，调用方只给桌面提示与工单短号：
 * 裸 IP、数值地址、十六进制/八进制等地址写法、IPv6 字面量、单段主机名、带尾点或空标签的写法、{@code localhost} 家族。
 * 判定全程为纯内存字符串检查，<b>不做任何 DNS 解析或网络探测</b>，也不从来信、Host 或任意地址推导信任来源。
 */
final class FeishuTicketProgressLink {

    private static final int ANCHOR_LENGTH = 20;
    private static final int MAX_LABEL_LENGTH = 63;

    private FeishuTicketProgressLink() {}

    /** 无可信入口或 runId 缺失时返回空串。 */
    static String anchor(String configuredEntry, String runId) {
        if (configuredEntry == null || runId == null || runId.isBlank()) {
            return "";
        }
        String entry = configuredEntry.trim();
        if (entry.isEmpty() || entry.indexOf('#') >= 0) {
            return "";
        }
        for (int i = 0; i < entry.length(); i++) {
            if (Character.isWhitespace(entry.charAt(i))) {
                return "";
            }
        }
        URI uri;
        try {
            uri = new URI(entry);
        } catch (URISyntaxException e) {
            return "";
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            return "";
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return "";
        }
        if (!isPublicDomainAuthority(uri)) {
            return "";
        }
        // 哈希输入必须是记录中的原 runId，不使用短号或用户输入。
        return entry + "#" + ContentHash.sha256(runId).substring(0, ANCHOR_LENGTH);
    }

    /** 权威部分必须恰好是「公共域名形式 host」或「该 host + 显式端口」，不接受任何其它写法。 */
    private static boolean isPublicDomainAuthority(URI uri) {
        String host = uri.getHost();
        String authority = uri.getRawAuthority();
        if (host == null || authority == null || !isPublicDomain(host)) {
            return false;
        }
        int port = uri.getPort();
        String expected = port > 0 ? host + ":" + port : host;
        return authority.equalsIgnoreCase(expected);
    }

    /**
     * 公共域名形式：至少两段标签；每段只含字母、数字与连字符且不以连字符开头或结尾；顶级域必须是纯字母。
     *
     * <p>顶级域为纯字母即可一次性排除全部地址写法：点分十进制、十六进制（{@code 0x7f000001}、{@code 0x7f.0.0.1}）、
     * 八进制与 IPv4 映射写法的最后一段都不是纯字母，浏览器也就不会把该 host 当作 IP 字面量；
     * 单段主机名、IPv6 字面量、空标签与尾点写法同样在此被排除。{@code localhost} 与 {@code *.localhost}
     * 按回环处理（单段已被排除，这里再拒绝顶级域为 {@code localhost}）。
     */
    private static boolean isPublicDomain(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        String[] labels = name.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (!isDomainLabel(label)) {
                return false;
            }
        }
        String tld = labels[labels.length - 1];
        return isAlphaOnly(tld) && !"localhost".equals(tld);
    }

    private static boolean isDomainLabel(String label) {
        if (label.isEmpty() || label.length() > MAX_LABEL_LENGTH) {
            return false;
        }
        if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
            return false;
        }
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAlphaOnly(String label) {
        if (label.length() < 2) {
            return false;
        }
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }
}
