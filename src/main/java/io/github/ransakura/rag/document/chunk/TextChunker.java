package io.github.ransakura.rag.document.chunk;

import io.github.ransakura.rag.config.ChunkingProperties;
import io.github.ransakura.rag.document.parse.ParsedBlock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用文本切块：优先在句子/换行处结束，超长时按固定窗口重叠。
 */
@Component
@RequiredArgsConstructor
public class TextChunker {

    private final ChunkingProperties properties;

    public List<TextChunk> chunk(List<ParsedBlock> blocks) {
        List<TextChunk> result = new ArrayList<>();
        int size = Math.max(1, properties.getSize());
        int overlap = Math.max(0, Math.min(properties.getOverlap(), size / 2));
        for (ParsedBlock block : blocks) {
            String text = normalize(block.content());
            if (text.isEmpty()) {
                continue;
            }
            int start = 0;
            while (start < text.length()) {
                int hardEnd = Math.min(start + size, text.length());
                int end = hardEnd;
                if (hardEnd < text.length()) {
                    int boundary = findBoundary(text, start + size / 2, hardEnd);
                    if (boundary > start) {
                        end = boundary + 1;
                    }
                }
                String piece = text.substring(start, end).trim();
                if (!piece.isEmpty()) {
                    result.add(new TextChunk(piece, block.sectionPath(), block.pageNo(), estimateTokens(piece)));
                }
                if (end >= text.length()) {
                    break;
                }
                start = Math.max(end - overlap, start + 1);
            }
        }
        return result;
    }

    private int findBoundary(String text, int lowerInclusive, int upperExclusive) {
        for (int i = upperExclusive - 1; i >= lowerInclusive; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '.' || c == '!' || c == '?'
                    || c == ';' || c == '；' || c == '\n') {
                return i;
            }
        }
        for (int i = upperExclusive - 1; i >= lowerInclusive; i--) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private String normalize(String content) {
        return content == null ? "" : content.replace("\r\n", "\n").replace('\r', '\n').trim();
    }

    public int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                continue;
            }
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            if (script == Character.UnicodeScript.HAN
                    || script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA
                    || script == Character.UnicodeScript.HANGUL) {
                cjk++;
            } else {
                other++;
            }
        }
        return Math.max(1, cjk + (int) Math.ceil(other / 4.0));
    }
}
