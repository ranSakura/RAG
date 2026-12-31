package io.github.ransakura.rag.chat.service;

import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从模型回答中解析 [n] 引用，只保留本次检索结果中真实存在的来源，按首次出现顺序去重。
 */
@Slf4j
public final class CitationParser {

    private static final Pattern REFERENCE = Pattern.compile("\\[(\\d+)]");

    private CitationParser() {
    }

    public static List<ChatCitation> parse(String answer, List<RetrievalHit> hits) {
        if (answer == null || hits == null || hits.isEmpty()) {
            return List.of();
        }
        Map<Integer, RetrievalHit> byRefNo = new LinkedHashMap<>();
        for (RetrievalHit hit : hits) {
            byRefNo.putIfAbsent(hit.refNo(), hit);
        }
        Set<Integer> referenced = new LinkedHashSet<>();
        Matcher matcher = REFERENCE.matcher(answer);
        while (matcher.find()) {
            int refNo;
            try {
                refNo = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException ex) {
                log.warn("忽略无法解析的引用编号: [{}]", matcher.group(1));
                continue;
            }
            if (!byRefNo.containsKey(refNo)) {
                log.warn("忽略不存在的引用编号: [{}]", refNo);
                continue;
            }
            referenced.add(refNo);
        }
        List<ChatCitation> citations = new ArrayList<>();
        for (Integer refNo : referenced) {
            RetrievalHit hit = byRefNo.get(refNo);
            citations.add(new ChatCitation(
                    hit.refNo(),
                    hit.chunkId(),
                    hit.documentId(),
                    hit.documentName(),
                    hit.sectionPath(),
                    hit.pageNo(),
                    hit.paragraphNo(),
                    quote(hit.content())
            ));
        }
        return List.copyOf(citations);
    }

    private static String quote(String content) {
        if (content == null) {
            return null;
        }
        String normalized = content.replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) {
            return null;
        }
        return normalized.length() <= 160 ? normalized : normalized.substring(0, 160) + "…";
    }
}
