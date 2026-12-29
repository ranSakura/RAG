package io.github.ransakura.rag.document.storage;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * 本地文件存储。路径由服务端生成，绝不使用客户端路径拼接磁盘位置。
 */
@Slf4j
@Component
public class LocalFileStorage implements FileStorage {

    private final Path baseDir;

    public LocalFileStorage(@Value("${app.storage-dir:./data/files}") String storageDir) {
        this.baseDir = Path.of(storageDir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(baseDir);
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建文件存储目录: " + baseDir, ex);
        }
    }

    @Override
    public StoredFile store(Long kbId, MultipartFile file, String fileName, String extension) {
        String storageKey = kbId + "/" + UUID.randomUUID() + "." + extension;
        Path target = resolveInsideBase(storageKey);
        try {
            Files.createDirectories(target.getParent());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = file.getInputStream();
                 DigestInputStream digestInput = new DigestInputStream(input, digest)) {
                Files.copy(digestInput, target, StandardCopyOption.REPLACE_EXISTING);
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            String mimeType = resolveMimeType(file.getContentType(), extension);
            return new StoredFile(storageKey, fileName, extension, mimeType, file.getSize(), sha256);
        } catch (IOException ex) {
            deleteQuietly(target);
            log.error("保存文件失败: storageKey={}", storageKey, ex);
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "文件保存失败");
        } catch (NoSuchAlgorithmException ex) {
            deleteQuietly(target);
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", ex);
        }
    }

    @Override
    public byte[] read(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "文件存储路径为空");
        }
        try {
            Path target = resolveInsideBase(storageKey);
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            log.error("读取文件失败: storageKey={}", storageKey, ex);
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "读取文档文件失败");
        }
    }

    @Override
    public void delete(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return;
        }
        try {
            Path target = resolveInsideBase(storageKey);
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            log.warn("删除文件失败: storageKey={}", storageKey, ex);
        }
    }

    private Path resolveInsideBase(String storageKey) {
        Path target = baseDir.resolve(storageKey).normalize();
        if (!target.startsWith(baseDir)) {
            throw new IllegalArgumentException("非法的存储路径");
        }
        return target;
    }

    private void deleteQuietly(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (IOException ignored) {
            // 原始保存失败的异常更重要，清理失败只做兜底。
        }
    }

    private String resolveMimeType(String provided, String extension) {
        if (provided != null && !provided.isBlank()) {
            return provided.length() > 128 ? provided.substring(0, 128) : provided;
        }
        return switch (extension.toLowerCase(Locale.ROOT)) {
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "md" -> "text/markdown";
            case "txt" -> "text/plain";
            default -> "application/octet-stream";
        };
    }
}
