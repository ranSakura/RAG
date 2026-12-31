package io.github.ransakura.rag.document.chunk;

import io.github.ransakura.rag.config.ChunkingProperties;
import io.github.ransakura.rag.document.parse.ParsedBlock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用文本切块：优先在句子/换行处结束，超长时按固定窗口重叠。
 *
 * <p>检索仍使用 child chunk；同一段内相邻 child 会归入一个 parent，问答时把 parent
 * 作为上下文提供给模型，这样召回精度与长上下文可以兼顾。</p>
 */
@Component
@RequiredArgsConstructor
public class TextChunker {

    private final ChunkingProperties properties;

    public List<TextChunk> chunk(List<ParsedBlock> blocks) {
        return chunk(blocks, properties.getSize(), properties.getOverlap(), properties.getParentSize());
    }

    public List<TextChunk> chunk(List<ParsedBlock> blocks, Integer sizeOverride,
                                 Integer overlapOverride, Integer parentSizeOverride) {
        List<TextChunk> result = new ArrayList<>();
        int size = Math.max(1, sizeOverride == null ? properties.getSize() : sizeOverride);
        int overlap = Math.max(0, Math.min(
                overlapOverride == null ? properties.getOverlap() : overlapOverride, size / 2));
        int parentSize = Math.max(size, parentSizeOverride == null ? properties.getParentSize() : parentSizeOverride);
        int paragraphNo = 0;
        List<PositionedPiece> pieces = new ArrayList<>();
        for (ParsedBlock block : blocks) {
            paragraphNo++;
            String text = normalize(block.content());
            if (text.isEmpty()) {
                continue;
            }
            for (Piece piece : split(text, size, overlap)) {
                pieces.add(new PositionedPiece(piece.text(), block.sectionPath(), block.pageNo(), paragraphNo));
            }
        }
        // 父块按目标大小跨解析块连续分组；文档很短时也能把相邻段落/页面合并成更完整的上下文。
        int groupStart = 0;
        while (groupStart < pieces.size()) {
            int groupEnd = groupStart;
            int chars = 0;
            while (groupEnd < pieces.size()) {
                int next = pieces.get(groupEnd).text().length();
                if (groupEnd > groupStart && chars + next > parentSize) {
                    break;
                }
                chars += next;
                groupEnd++;
            }
            String parentContent = joinPieces(pieces, groupStart, groupEnd);
            for (int i = groupStart; i < groupEnd; i++) {
                PositionedPiece piece = pieces.get(i);
                result.add(new TextChunk(piece.text(), piece.sectionPath(), piece.pageNo(),
                        estimateTokens(piece.text()), piece.paragraphNo(), parentContent));
            }
            groupStart = groupEnd;
        }
        return result;
    }

    private List<Piece> split(String text, int size, int overlap) {
        List<Piece> pieces = new ArrayList<>();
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
                pieces.add(new Piece(piece));
            }
            if (end >= text.length()) {
                break;
            }
            start = Math.max(end - overlap, start + 1);
        }
        return pieces;
    }

    private String joinPieces(List<PositionedPiece> pieces, int start, int end) {
        StringBuilder builder = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (builder.length() > 0) {
                builder.append("\n\n");
            }
            builder.append(pieces.get(i).text());
        }
        return builder.toString();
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

    private record Piece(String text) {
    }

    private record PositionedPiece(String text, String sectionPath, Integer pageNo, int paragraphNo) {
    }
}
