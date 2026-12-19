package dev.sayhi.agent.tools;

import java.util.regex.Pattern;

public final class SecretRedactor {
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(?:bearer\\s+\\S{10,}|sk-[\\w-]{16,}|eyJ[\\w-]{16,}\\.[\\w.-]{10,}|"
                    + "(?:[\\w-]+[_-])?(?:password|api[_-]?key|access[_-]?token|secret[_-]?key|refresh[_-]?token"
                    + "|app[_-]?secret|client[_-]?secret|event[_-]?token|hub[_-]?token|admin[_-]?token)\\b"
                    + "[\"']?\\s*[:=]\\s*[\"']?[^\\s\"',;]{6,})");

    private SecretRedactor() {}

    public static String redact(String text) {
        return SECRET.matcher(text).replaceAll("[已隐藏]");
    }
}
