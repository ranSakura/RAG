package io.github.ransakura.rag.document.service;

import io.github.ransakura.rag.chat.client.AtomicChatStreamControl;
import io.github.ransakura.rag.chat.client.ChatClient;
import io.github.ransakura.rag.chat.client.ChatCompletionRequest;
import io.github.ransakura.rag.chat.client.ChatCompletionResult;
import io.github.ransakura.rag.chat.client.ChatTurn;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.document.chunk.TextChunk;
import io.github.ransakura.rag.document.entity.Document;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 文档摘要：真实 LLM 可用时生成 160 字内摘要；Mock、异常或空结果时退回抽取式摘要，
 * 因此入库主流程不会因为摘要调用失败而失败。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentSummaryService {

    private static final int EXCERPT_CHARS = 4500;
    private static final int SUMMARY_CHARS = 320;

    private final List<ChatClient> chatClients;
    private final ChatProperties chatProperties;

    public String summarize(Document document, List<TextChunk> chunks) {
        String excerpt = excerpt(chunks);
        if (excerpt.isBlank()) {
            return null;
        }
        if (!"mock".equalsIgnoreCase(chatProperties.getProvider())) {
            try {
                ChatClient client = resolveClient();
                if (client != null) {
                    String prompt = "请用不超过160个中文字概括下面文档的主题、关键对象、方法与结论，"
                            + "不要编造文档中没有的信息，不要输出引用编号。\n\n文档名：" + document.getFileName()
                            + "\n\n" + excerpt;
                    ChatCompletionRequest request = new ChatCompletionRequest(
                            List.of(new ChatTurn("system", "你是知识库文档摘要助手。"),
                                    new ChatTurn("user", prompt)), 0);
                    ChatCompletionResult result = client.stream(request, new AtomicChatStreamControl(), ignored -> {
                    });
                    String summary = clean(result == null ? null : result.content());
                    if (!summary.isBlank()) {
                        return limit(summary);
                    }
                }
            } catch (Exception ex) {
                log.warn("LLM 生成摘要失败，降级为抽取式摘要: documentId={}, reason={}",
                        document.getId(), ex.getMessage());
            }
        }
        return limit(extractive(document, excerpt));
    }

    private ChatClient resolveClient() {
        for (ChatClient client : chatClients) {
            if (client.name().equalsIgnoreCase(chatProperties.getProvider())) {
                return client;
            }
        }
        return null;
    }

    private String excerpt(List<TextChunk> chunks) {
        StringBuilder builder = new StringBuilder();
        for (TextChunk chunk : chunks) {
            if (builder.length() >= EXCERPT_CHARS) {
                break;
            }
            int remaining = EXCERPT_CHARS - builder.length();
            String content = chunk.content() == null ? "" : chunk.content();
            builder.append(content, 0, Math.min(remaining, content.length())).append("\n");
        }
        return builder.toString().trim();
    }

    private String extractive(Document document, String excerpt) {
        String normalized = excerpt.replaceAll("\\s+", " ").trim();
        int end = -1;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == '。' || c == '！' || c == '？') {
                end = i + 1;
                break;
            }
        }
        String first = end > 0 ? normalized.substring(0, end) : normalized;
        String summary = "《" + document.getFileName() + "》："
                + (first.length() > 240 ? first.substring(0, 240) + "…" : first);
        return clean(summary);
    }

    private String clean(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("**", "").replace('\n', ' ').trim();
    }

    private String limit(String text) {
        if (text == null) {
            return null;
        }
        String value = text.trim();
        return value.length() <= SUMMARY_CHARS ? value : value.substring(0, SUMMARY_CHARS);
    }
}
