package io.github.ransakura.rag.chat.client;

import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.embedding.ModelProviderException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MockChatClientTest {

    private ChatProperties properties;
    private MockChatClient client;

    @BeforeEach
    void setUp() {
        properties = new ChatProperties();
        properties.setMockChunkChars(4);
        properties.setMockDelayMs(0);
        client = new MockChatClient(properties);
    }

    @Test
    void shouldStreamDeterministicAnswerInChunksWhenSourcesExist() {
        List<String> deltas = new ArrayList<>();
        ChatCompletionResult result = client.stream(request(2), new AtomicChatStreamControl(), deltas::add);

        assertEquals("mock", client.name());
        assertTrue(result.content().contains("[1]"));
        assertEquals(result.content(), String.join("", deltas));
        assertTrue(deltas.size() > 1);
        assertTrue(deltas.stream().allMatch(delta -> delta.length() <= 4));
        assertTrue(result.promptTokens() > 0);
        assertTrue(result.completionTokens() > 0);
        assertEquals("mock-chat", result.model());
    }

    @Test
    void shouldUseRefusalTextWhenNoSourcesExist() {
        List<String> deltas = new ArrayList<>();
        ChatCompletionResult result = client.stream(request(0), new AtomicChatStreamControl(), deltas::add);

        assertEquals(properties.getRefusalText(), result.content());
        assertFalse(result.content().contains("[1]"));
        assertEquals(result.content(), String.join("", deltas));
    }

    @Test
    void shouldSimulateRetryableFailuresOnlyForConfiguredNumberOfCalls() {
        properties.setMockFailureCount(1);
        MockChatClient flakyClient = new MockChatClient(properties);

        ModelProviderException first = assertThrows(ModelProviderException.class,
                () -> flakyClient.stream(request(1), new AtomicChatStreamControl(), delta -> {
                }));
        assertTrue(first.isRetryable());

        ChatCompletionResult second = flakyClient.stream(request(1), new AtomicChatStreamControl(), delta -> {
        });
        assertTrue(second.content().contains("[1]"));
    }

    @Test
    void shouldStopWhenCancelledBeforeFirstDelta() {
        AtomicChatStreamControl control = new AtomicChatStreamControl();
        control.cancel();

        ModelProviderException exception = assertThrows(ModelProviderException.class,
                () -> client.stream(request(1), control, delta -> {
                }));

        assertFalse(exception.isRetryable());
    }

    private ChatCompletionRequest request(int sourceCount) {
        return new ChatCompletionRequest(
                List.of(new ChatTurn("system", "系统"), new ChatTurn("user", "问题")),
                sourceCount);
    }
}
