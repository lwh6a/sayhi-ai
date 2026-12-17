package dev.sayhi.agent.tools.document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

public final class DocumentTextExtractor {
    private DocumentTextExtractor() {}

    public static String extract(String name, byte[] bytes) throws IOException {
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "txt", "md", "markdown", "csv" -> StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(bytes)).toString();
            case "pdf" -> {
                try (var pdf = Loader.loadPDF(bytes)) {
                    yield new PDFTextStripper().getText(pdf);
                }
            }
            case "docx" -> {
                try (var word = new XWPFDocument(new ByteArrayInputStream(bytes));
                     var extractor = new XWPFWordExtractor(word)) {
                    yield extractor.getText();
                }
            }
            default -> throw new UnsupportedFormatException();
        };
    }

    public static class UnsupportedFormatException extends IOException {
        public UnsupportedFormatException() {
            super("支持 DOCX、文字型 PDF 和 UTF-8 编码的 Markdown、TXT、CSV 文件");
        }
    }
}
