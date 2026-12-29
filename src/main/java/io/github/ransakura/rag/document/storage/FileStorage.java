package io.github.ransakura.rag.document.storage;

import org.springframework.web.multipart.MultipartFile;

public interface FileStorage {

    StoredFile store(Long kbId, MultipartFile file, String fileName, String extension);

    byte[] read(String storageKey);

    void delete(String storageKey);
}
