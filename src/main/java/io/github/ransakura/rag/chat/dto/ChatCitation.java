package io.github.ransakura.rag.chat.dto;

/**
 * 回答引用的检索来源。refNo 对应回答正文中的 [refNo]；quote 用于前端在原文中高亮定位。
 */
public record ChatCitation(
        int refNo,
        String chunkId,
        Long documentId,
        String documentName,
        String sectionPath,
        Integer pageNo,
        Integer paragraphNo,
        String quote
) {

    /** 兼容旧调用方。 */
    public ChatCitation(int refNo, String chunkId, Long documentId, String documentName,
                        String sectionPath, Integer pageNo) {
        this(refNo, chunkId, documentId, documentName, sectionPath, pageNo, null, null);
    }
}
