package io.github.ransakura.rag.document.parse;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentParserTest {

    private final DocumentParser parser = new DocumentParser();

    @Test
    void shouldParseMarkdownByHeadingPathAndIgnoreFenceHeading() {
        String markdown = "# 标题一\n第一段内容。\n## 小节\n第二段内容。\n```java\n# not heading\n```\n# 标题二\n结束\n";

        List<ParsedBlock> blocks = parser.parse("md", markdown.getBytes(StandardCharsets.UTF_8));

        assertEquals(3, blocks.size());
        assertEquals("标题一", blocks.get(0).sectionPath());
        assertEquals("第一段内容。", blocks.get(0).content());
        assertEquals("标题一 > 小节", blocks.get(1).sectionPath());
        assertTrue(blocks.get(1).content().contains("# not heading"));
        assertEquals("标题二", blocks.get(2).sectionPath());
        assertEquals("结束", blocks.get(2).content());
    }

    @Test
    void shouldParsePdfByPageWithPageNumber() throws Exception {
        byte[] pdf;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(PDType1Font.HELVETICA, 12);
                stream.newLineAtOffset(50, 700);
                stream.showText("Hello PDF");
                stream.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            pdf = out.toByteArray();
        }

        List<ParsedBlock> blocks = parser.parse("pdf", pdf);

        assertEquals(1, blocks.size());
        assertEquals(1, blocks.get(0).pageNo());
        assertTrue(blocks.get(0).content().contains("Hello PDF"));
    }

    @Test
    void shouldStripBomBeforeMarkdownHeadingMatching() {
        String markdown = "\uFEFF# 标题一\n第一段内容。\n";

        List<ParsedBlock> blocks = parser.parse("md", markdown.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, blocks.size());
        assertEquals("标题一", blocks.get(0).sectionPath());
        assertEquals("第一段内容。", blocks.get(0).content());
    }

    @Test
    void shouldParsePlainTextAndStripBom() {
        List<ParsedBlock> blocks = parser.parse("txt", "\uFEFF第一段\r\n第二段".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, blocks.size());
        assertEquals("第一段\n第二段", blocks.get(0).content());
    }
}
