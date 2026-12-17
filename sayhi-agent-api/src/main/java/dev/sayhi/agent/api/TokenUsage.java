package dev.sayhi.agent.api;

/** Pi 把缓存读取、缓存写入与未命中缓存的输入分开统计。 */
public record TokenUsage(long input, long output, long cacheRead, long cacheWrite) {
    public static final TokenUsage ZERO = new TokenUsage(0, 0, 0, 0);

    public long getTotal() {
        return input + output + cacheRead + cacheWrite;
    }

    public TokenUsage plus(TokenUsage value) {
        return new TokenUsage(input + value.input, output + value.output,
                cacheRead + value.cacheRead, cacheWrite + value.cacheWrite);
    }

    public TokenUsage since(TokenUsage before) {
        return new TokenUsage(input - before.input, output - before.output,
                cacheRead - before.cacheRead, cacheWrite - before.cacheWrite);
    }
}
