package io.github.ransakura.rag.chat.dto;

/**
 * 回答引用的检索来源。refNo 对应回答正文中的 [refNo]。
 */
public record ChatCitation(
        int refNo,
        String chunkId,
        Long documentId,
        String documentName,
        String sectionPath,
        Integer pageNo
) {
}
