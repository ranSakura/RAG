package io.github.ransakura.rag.chat.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.github.ransakura.rag.config.ChatProperties;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiCompatibleChatClientTest {

    @Test
    void shouldRequestStreamUsageAndParseUsageOnlyChunk() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String body = """
                    data: {"model":"test-model","choices":[{"delta":{"content":"你"}}]}

                    data: {"model":"test-model","choices":[{"delta":{"content":"好"}}]}

                    data: {"model":"test-model","choices":[],"usage":{"prompt_tokens":12,"completion_tokens":7}}

                    data: [DONE]

                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            ChatProperties properties = new ChatProperties();
            properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            properties.setApiKey("test-key");
            properties.setModel("test-model");
            properties.setTimeoutSeconds(5);
            OpenAiCompatibleChatClient client = new OpenAiCompatibleChatClient(properties, objectMapper);
            List<String> deltas = new ArrayList<>();
            ChatCompletionRequest request = new ChatCompletionRequest(
                    List.of(new ChatTurn("user", "你好")), 1);

            ChatCompletionResult result = client.stream(request, new AtomicChatStreamControl(), deltas::add);

            JsonNode sent = objectMapper.readTree(requestBody.get());
            assertTrue(sent.path("stream").asBoolean());
            assertTrue(sent.path("stream_options").path("include_usage").asBoolean());
            assertEquals("你好", result.content());
            assertEquals(List.of("你", "好"), deltas);
            assertEquals(12, result.promptTokens());
            assertEquals(7, result.completionTokens());
            assertEquals("test-model", result.model());
        } finally {
            server.stop(0);
        }
    }
}
