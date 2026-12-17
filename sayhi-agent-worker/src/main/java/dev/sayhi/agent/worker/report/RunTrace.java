package dev.sayhi.agent.worker.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;

/** 只记录本次 RPC 的可见事件。禁止直接序列化 Pi 的消息对象或私有会话文件。 */
public class RunTrace implements Closeable {
    private final ObjectMapper json;
    private final BufferedWriter writer;
    private final String role;
    private final int step;

    public RunTrace(ObjectMapper json, Path directory, int step, String role) throws IOException {
        this.json = json;
        this.step = step;
        this.role = role;
        Files.createDirectories(directory);
        writer = Files.newBufferedWriter(directory.resolve("trace.jsonl"), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public void write(String event, int turn, Object data) throws IOException {
        writer.write(json.writeValueAsString(Map.of("time", Instant.now(), "event", event, "step", step,
                "role", role, "turn", turn, "data", data)));
        writer.newLine();
        writer.flush();
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
