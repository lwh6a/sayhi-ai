package dev.sayhi.agent.hub.business;

import dev.sayhi.agent.tools.ContentHash;
import dev.sayhi.agent.tools.SecretRedactor;
import dev.sayhi.agent.tools.document.DocumentTextExtractor;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Component
public class DocumentReader {
    public record Document(String name, long size, String sha256, String text) {}

    public List<Document> read(List<MultipartFile> files) {
        if (files.isEmpty() || files.size() > 5 || files.stream().mapToLong(MultipartFile::getSize).sum() > 20L * 1024 * 1024) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每次可上传 1 至 5 个文件，合计不超过 20 MB");
        }
        return files.stream().map(this::extract).toList();
    }

    private Document extract(MultipartFile file) {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 255 || name.matches("(?s).*[\\\\/\\p{Cntrl}].*")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件名无效，请使用简短的文件名");
        }
        if (file.isEmpty() || file.getSize() > 10L * 1024 * 1024) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件不能为空，单个文件不能超过 10 MB");
        }
        byte[] bytes;
        String text;
        try {
            bytes = file.getBytes();
            text = DocumentTextExtractor.extract(name, bytes);
        } catch (DocumentTextExtractor.UnsupportedFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException | RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取 " + name + "，请检查格式、编码或密码保护");
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isBlank() || text.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 没有可读取的正文，扫描件请先做文字识别");
        }
        if (text.length() > 500_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 的正文超过 50 万字符，请拆分文档");
        }
        if (!SecretRedactor.redact(text).equals(text) || !SecretRedactor.redact(name).equals(name)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件中含疑似凭据，请先脱敏");
        }
        return new Document(name, bytes.length, ContentHash.sha256(bytes), text);
    }
}
