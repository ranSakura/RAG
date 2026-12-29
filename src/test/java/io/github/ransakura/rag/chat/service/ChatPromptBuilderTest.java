package io.github.ransakura.rag.chat.service;

import io.github.ransakura.rag.chat.client.ChatCompletionRequest;
import io.github.ransakura.rag.chat.client.ChatTurn;
import io.github.ransakura.rag.chat.entity.ChatMessage;
import io.github.ransakura.rag.chat.enums.ChatRole;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatPromptBuilderTest {

    private ChatProperties properties;
    private ChatPromptBuilder builder;

    @BeforeEach
    void setUp() {
        properties = new ChatProperties();
        properties.setHistoryRounds(2);
        properties.setHistoryMaxTokens(1000);
        builder = new ChatPromptBuilder(properties);
    }

    @Test
    void shouldBuildSystemPromptWithSourcesAndChronologicalHistory() {
        List<RetrievalHit> hits = List.of(
                hit(1, "10:0", 10L, "值班手册", "第二章 Redis", 2, "Redis 先用 Lua 预扣库存"),
                hit(2, "20:1", 20L, "压测报告", null, null, "300 并发下 Tomcat 线程不足"));
        List<ChatTurn> history = List.of(
                new ChatTurn("user", "前一个问题"),
                new ChatTurn("assistant", "前一个回答"));
        ChatCompletionRequest request = builder.build(hits, history, "当前问题");

        assertEquals(2, request.sourceCount());
        assertEquals(4, request.messages().size());
        assertEquals("system", request.messages().get(0).role());
        String system = request.messages().get(0).content();
        assertTrue(system.contains("[1] 文档：《值班手册》"));
        assertTrue(system.contains("章节：第二章 Redis"));
        assertTrue(system.contains("页码：2"));
        assertTrue(system.contains("Redis 先用 Lua 预扣库存"));
        assertTrue(system.contains("[2] 文档：《压测报告》"));
        assertTrue(system.contains(properties.getRefusalText()));
        assertEquals("前一个问题", request.messages().get(1).content());
        assertEquals("前一个回答", request.messages().get(2).content());
        assertEquals("user", request.messages().get(3).role());
        assertEquals("当前问题", request.messages().get(3).content());
    }

    @Test
    void shouldKeepOnlyLastRoundsWithinRoundLimit() {
        List<ChatMessage> messages = List.of(
                message(ChatRole.USER, "问题1"),
                message(ChatRole.ASSISTANT, "回答1"),
                message(ChatRole.USER, "问题2"),
                message(ChatRole.ASSISTANT, "回答2"),
                message(ChatRole.USER, "问题3"),
                message(ChatRole.ASSISTANT, "回答3"));

        List<ChatTurn> history = builder.buildHistory(messages);

        assertEquals(4, history.size());
        assertEquals("问题2", history.get(0).content());
        assertEquals("回答2", history.get(1).content());
        assertEquals("问题3", history.get(2).content());
        assertEquals("回答3", history.get(3).content());
    }

    @Test
    void shouldDropOldestCompleteRoundsWhenHistoryTokenBudgetIsExceeded() {
        properties.setHistoryRounds(3);
        properties.setHistoryMaxTokens(2);
        List<ChatMessage> messages = List.of(
                message(ChatRole.USER, "u1"),
                message(ChatRole.ASSISTANT, "a1"),
                message(ChatRole.USER, "u2"),
                message(ChatRole.ASSISTANT, "a2"),
                message(ChatRole.USER, "u3"),
                message(ChatRole.ASSISTANT, "a3"));

        List<ChatTurn> history = builder.buildHistory(messages);

        assertEquals(2, history.size());
        assertEquals("u3", history.get(0).content());
        assertEquals("a3", history.get(1).content());
    }

    @Test
    void shouldIgnoreUnpairedMessagesAndTrimOversizedConversation() {
        List<ChatMessage> messages = List.of(
                message(ChatRole.USER, "没有回答的问题"),
                message(ChatRole.USER, "问题2"),
                message(ChatRole.ASSISTANT, "回答2"),
                message(ChatRole.ASSISTANT, "多余的助手消息"));

        List<ChatTurn> history = builder.buildHistory(messages);

        assertEquals(2, history.size());
        assertEquals("问题2", history.get(0).content());
        assertEquals("回答2", history.get(1).content());
    }

    private ChatMessage message(ChatRole role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role.name());
        message.setContent(content);
        return message;
    }

    private RetrievalHit hit(int refNo, String chunkId, Long documentId, String documentName,
                             String sectionPath, Integer pageNo, String content) {
        return new RetrievalHit(refNo, chunkId, documentId, documentName, 0, sectionPath, pageNo, content, 0.9);
    }
}
