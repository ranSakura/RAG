package io.github.ransakura.rag.document.dto;

public record DocumentUploadResponse(Long documentId, Long taskId, String fileName, String status) {
}
