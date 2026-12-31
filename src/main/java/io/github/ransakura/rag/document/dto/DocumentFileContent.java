package io.github.ransakura.rag.document.dto;

public record DocumentFileContent(
        String fileName,
        String mimeType,
        String fileExt,
        byte[] content
) {
}
