package io.github.ransakura.rag.document.parse;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文档解析：PDF 按页、Markdown 按标题层级、TXT 通用纯文本、DOCX 通过 Tika 抽文本。
 */
@Component
public class DocumentParser {

    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");

    public List<ParsedBlock> parse(String extension, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "文档内容为空");
        }
        return switch (extension == null ? "" : extension.toLowerCase()) {
            case "pdf" -> parsePdf(bytes);
            case "md" -> parseMarkdown(new String(bytes, StandardCharsets.UTF_8));
            case "txt" -> parsePlainText(new String(bytes, StandardCharsets.UTF_8));
            case "docx" -> parseWithTika(bytes);
            default -> throw new BizException(ErrorCode.DOCUMENT_UNSUPPORTED, "不支持的文档类型: " + extension);
        };
    }

    private List<ParsedBlock> parsePlainText(String raw) {
        String text = clean(raw);
        if (text.isEmpty()) {
            return List.of();
        }
        return List.of(new ParsedBlock(text, null, null));
    }

    private List<ParsedBlock> parseMarkdown(String raw) {
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (!normalized.isEmpty() && normalized.charAt(0) == '\uFEFF') {
            normalized = normalized.substring(1);
        }
        List<ParsedBlock> blocks = new ArrayList<>();
        Deque<String> headings = new ArrayDeque<>();
        StringBuilder current = new StringBuilder();
        boolean inFence = false;
        char fenceChar = '`';
        int fenceLength = 3;

        for (String line : normalized.split("\n", -1)) {
            String trimmed = line.trim();
            boolean fenceLine = trimmed.startsWith("```") || trimmed.startsWith("~~~");
            if (fenceLine) {
                char c = trimmed.charAt(0);
                int length = 0;
                while (length < trimmed.length() && trimmed.charAt(length) == c) {
                    length++;
                }
                if (!inFence) {
                    inFence = true;
                    fenceChar = c;
                    fenceLength = length;
                } else if (c == fenceChar && length >= fenceLength) {
                    inFence = false;
                }
                current.append(line).append('\n');
                continue;
            }

            Matcher matcher = inFence ? null : MARKDOWN_HEADING.matcher(line);
            if (matcher != null && matcher.matches()) {
                flushMarkdown(blocks, current, headings);
                if (current.length() > 0) {
                    current.setLength(0);
                }
                int level = matcher.group(1).length();
                while (headings.size() >= level) {
                    headings.removeLast();
                }
                headings.addLast(matcher.group(2).trim());
                continue;
            }
            current.append(line).append('\n');
        }
        // 处理“标题在文末”的情况：即使没有正文，也保留一个标题块，确保标题可见。
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            blocks.add(new ParsedBlock(tail, pathOf(headings), null));
        } else if (!headings.isEmpty()) {
            String path = pathOf(headings);
            blocks.add(new ParsedBlock(path, path, null));
        }
        return blocks;
    }

    private void flushMarkdown(List<ParsedBlock> blocks, StringBuilder current, Deque<String> headings) {
        String text = current.toString().trim();
        if (!text.isEmpty()) {
            blocks.add(new ParsedBlock(text, pathOf(headings), null));
        }
        current.setLength(0);
    }

    private String pathOf(Deque<String> headings) {
        if (headings.isEmpty()) {
            return null;
        }
        return String.join(" > ", headings);
    }

    private List<ParsedBlock> parsePdf(byte[] bytes) {
        List<ParsedBlock> blocks = new ArrayList<>();
        try (PDDocument document = PDDocument.load(bytes)) {
            int pages = document.getNumberOfPages();
            for (int page = 1; page <= pages; page++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = clean(stripper.getText(document));
                if (!text.isEmpty()) {
                    blocks.add(new ParsedBlock(text, null, page));
                }
            }
        } catch (IOException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "PDF 解析失败: " + ex.getMessage());
        }
        return blocks;
    }

    private List<ParsedBlock> parseWithTika(byte[] bytes) {
        try (InputStream input = new ByteArrayInputStream(bytes)) {
            AutoDetectParser parser = new AutoDetectParser();
            BodyContentHandler handler = new BodyContentHandler(-1);
            Metadata metadata = new Metadata();
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, "document.docx");
            parser.parse(input, handler, metadata, new ParseContext());
            String text = clean(handler.toString());
            if (text.isEmpty()) {
                return List.of();
            }
            return List.of(new ParsedBlock(text, null, null));
        } catch (Exception ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "DOCX 解析失败: " + ex.getMessage());
        }
    }

    private String clean(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\uFEFF", "")
                .trim();
    }
}
