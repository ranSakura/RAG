package io.github.ransakura.rag.document.storage;

public record StoredFile(
        String storageKey,
        String fileName,
        String fileExt,
        String mimeType,
        long fileSize,
        String fileSha256
) {
}
