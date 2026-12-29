package io.github.ransakura.rag.document.parse;

public record ParsedBlock(String content, String sectionPath, Integer pageNo) {
}
