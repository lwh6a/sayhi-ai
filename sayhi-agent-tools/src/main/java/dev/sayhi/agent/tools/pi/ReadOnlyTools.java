package dev.sayhi.agent.tools.pi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** Pi 必须同时加载工具白名单和目录限制扩展。 */
public final class ReadOnlyTools {
    public static final String SCOPE_COMMAND = "sayhi-read-scope";
    private final Path extension;

    public ReadOnlyTools(Path dataDir) throws IOException {
        extension = dataDir.toAbsolutePath().resolve("read-scope.mjs");
        try (var resource = ReadOnlyTools.class.getResourceAsStream("/pi/read-scope.mjs")) {
            if (resource == null) {
                throw new IOException("缺少只读目录限制扩展 pi/read-scope.mjs");
            }
            Files.copy(resource, extension, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void configure(ProcessBuilder builder, Path definitions, List<String> attachments) {
        builder.command().addAll(List.of("--tools", "read,grep,find,ls",
                "--no-approve", "--no-extensions", "--extension", extension.toString()));
        builder.environment().put("SAYHI_DEFINITIONS", definitions.toString());
        builder.environment().put("SAYHI_ATTACHMENTS", String.join("\n", attachments));
    }
}
