package io.github.ransakura.rag.document.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalFileStorageTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldStoreFileWithGeneratedKeyAndSha256() throws Exception {
        LocalFileStorage storage = new LocalFileStorage(tempDir.toString());
        byte[] content = "hello world".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile("file", "note.txt", "text/plain", content);

        StoredFile stored = storage.store(5L, file, "note.txt", "txt");

        assertEquals("note.txt", stored.fileName());
        assertEquals("txt", stored.fileExt());
        assertEquals("text/plain", stored.mimeType());
        assertEquals(content.length, stored.fileSize());
        String expectedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        assertEquals(expectedSha, stored.fileSha256());
        assertTrue(stored.storageKey().startsWith("5/"));
        Path storedPath = tempDir.resolve(stored.storageKey());
        assertTrue(Files.exists(storedPath));
        assertEquals("hello world", Files.readString(storedPath));

        storage.delete(stored.storageKey());
        assertFalse(Files.exists(storedPath));
    }

    @Test
    void shouldThrowWhenBaseDirectoryIsFile() throws Exception {
        Path notDirectory = tempDir.resolve("file.txt");
        Files.writeString(notDirectory, "x");

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new LocalFileStorage(notDirectory.toString()));
    }

    @Test
    void shouldSanitizeClientFileNameAndExtension() {
        assertEquals("evil.txt", FileNames.sanitizeOriginalName("C:\\folder\\..\\evil.txt"));
        assertEquals("a.md", FileNames.sanitizeOriginalName("dir/a.md"));
        assertEquals("document", FileNames.sanitizeOriginalName(null));
        assertEquals("pdf", FileNames.extensionOf("REPORT.PDF"));
        assertEquals("", FileNames.extensionOf("README"));
    }
}
