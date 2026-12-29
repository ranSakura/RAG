package io.github.ransakura.rag.document.storage;

import java.util.Locale;

public final class FileNames {

    private FileNames() {
    }

    /**
     * 只保留文件名本身，去掉客户端可能带上的目录部分和控制字符。
     */
    public static String sanitizeOriginalName(String originalFilename) {
        if (originalFilename == null) {
            return "document";
        }
        String normalized = originalFilename.replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        String name = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        name = name.replaceAll("\\p{Cntrl}", "").trim();
        return name.isEmpty() ? "document" : name;
    }

    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int lastDot = fileName.lastIndexOf('.');
        if (lastDot < 0 || lastDot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(lastDot + 1).toLowerCase(Locale.ROOT);
    }
}
