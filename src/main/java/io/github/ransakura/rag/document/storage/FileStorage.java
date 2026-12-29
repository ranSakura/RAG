package io.github.ransakura.rag.document.storage;

import org.springframework.web.multipart.MultipartFile;

public interface FileStorage {

    StoredFile store(Long kbId, MultipartFile file, String fileName, String extension);

    void delete(String storageKey);
}
