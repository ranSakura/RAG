package io.github.ransakura.rag.chat.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.ransakura.rag.common.util.TokenEstimator;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.embedding.ModelProviderException;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * OpenAI 兼容 Chat Completions 流式实现。使用 JDK HttpClient 发起 POST，解析 SSE 的 delta.content。
 * 未配置 apiKey/model/baseUrl 时调用会抛出 ModelProviderException。
 */
@Component
public class OpenAiCompatibleChatClient implements ChatClient {

    public static final String NAME = "openai";

    private final ChatProperties properties;
    private final ObjectMapper objectMapper;

    public OpenAiCompatibleChatClient(ChatProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ChatCompletionResult stream(ChatCompletionRequest request,
                                       ChatStreamControl control,
                                       Consumer<String> onDelta) {
        if (request == null) {
            throw new ModelProviderException("对话请求不能为空", false);
        }
        String baseUrl = trimToEmpty(properties.getBaseUrl());
        String apiKey = trimToEmpty(properties.getApiKey());
        String model = trimToEmpty(properties.getModel());
        if (baseUrl.isEmpty() || apiKey.isEmpty() || model.isEmpty()) {
            throw new ModelProviderException("OpenAI 兼容对话配置不完整", false);
        }
        int timeoutSeconds = Math.max(1, properties.getTimeoutSeconds());
        String requestBody = buildRequestBody(model, request);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        HttpRequest httpRequest;
        try {
            httpRequest = HttpRequest.newBuilder(
                            URI.create(baseUrl.replaceAll("/+$", "") + "/chat/completions"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException ex) {
            throw new ModelProviderException("模型服务地址不合法", ex, false);
        }
        CompletableFuture<HttpResponse<InputStream>> future = client.sendAsync(
                httpRequest, HttpResponse.BodyHandlers.ofInputStream());
        if (control != null) {
            control.onCancel(() -> future.cancel(true));
        }
        HttpResponse<InputStream> response;
        try {
            response = future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException("模型服务调用被中断", ex, false);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new ModelProviderException("模型服务调用超时", ex, true);
        } catch (CancellationException ex) {
            throw cancelled();
        } catch (ExecutionException ex) {
            if (control != null && control.isCancelled()) {
                throw cancelled();
            }
            throw new ModelProviderException("模型服务调用失败", ex.getCause(), true);
        }
        if (response.statusCode() != 200) {
            String errorBody = readErrorBody(response);
            int status = response.statusCode();
            boolean retryable = status == 408 || status == 429 || status >= 500;
            throw new ModelProviderException(
                    "模型服务返回 HTTP " + status + (errorBody.isEmpty() ? "" : ": " + errorBody),
                    retryable);
        }
        InputStream body = response.body();
        if (control != null) {
            control.onCancel(() -> closeQuietly(body));
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        CompletableFuture.delayedExecutor(timeoutSeconds, TimeUnit.SECONDS).execute(() -> {
            timedOut.set(true);
            closeQuietly(body);
        });
        StringBuilder answer = new StringBuilder();
        Integer promptTokens = null;
        Integer completionTokens = null;
        String modelName = model;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (control != null && control.isCancelled()) {
                    throw cancelled();
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith(":") || trimmed.startsWith("event:")) {
                    continue;
                }
                if (!trimmed.startsWith("data:")) {
                    continue;
                }
                String data = trimmed.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    break;
                }
                JsonNode chunk;
                try {
                    chunk = objectMapper.readTree(data);
                } catch (JsonProcessingException ex) {
                    throw new ModelProviderException("模型服务响应解析失败", ex, true);
                }
                if (chunk.has("error")) {
                    String message = chunk.path("error").path("message").asText("unknown error");
                    throw new ModelProviderException("模型服务返回错误: " + message, false);
                }
                if (chunk.hasNonNull("model")) {
                    modelName = chunk.get("model").asText();
                }
                JsonNode usage = chunk.get("usage");
                if (usage != null && usage.isObject()) {
                    if (usage.has("prompt_tokens")) {
                        promptTokens = usage.get("prompt_tokens").asInt();
                    }
                    if (usage.has("completion_tokens")) {
                        completionTokens = usage.get("completion_tokens").asInt();
                    }
                }
                JsonNode choices = chunk.path("choices");
                if (choices.isArray() && !choices.isEmpty()) {
                    JsonNode contentNode = choices.get(0).path("delta").get("content");
                    if (contentNode != null && !contentNode.isNull()) {
                        String piece = contentNode.asText();
                        if (!piece.isEmpty()) {
                            if (control != null && control.isCancelled()) {
                                throw cancelled();
                            }
                            answer.append(piece);
                            onDelta.accept(piece);
                        }
                    }
                }
            }
        } catch (IOException ex) {
            if (control != null && control.isCancelled()) {
                throw cancelled();
            }
            if (timedOut.get()) {
                throw new ModelProviderException("模型服务流读取超时", ex, true);
            }
            throw new ModelProviderException("模型服务流读取失败", ex, true);
        }
        if (control != null && control.isCancelled()) {
            throw cancelled();
        }
        if (answer.length() == 0) {
            throw new ModelProviderException("模型服务未返回内容", false);
        }
        int prompt = promptTokens != null ? promptTokens : estimatePromptTokens(request);
        int completion = completionTokens != null
                ? completionTokens
                : TokenEstimator.estimate(answer.toString());
        return new ChatCompletionResult(answer.toString(), prompt, completion, modelName);
    }

    private String buildRequestBody(String model, ChatCompletionRequest request) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", model);
        ArrayNode messages = root.putArray("messages");
        for (ChatTurn turn : request.messages()) {
            ObjectNode node = messages.addObject();
            node.put("role", turn.role());
            node.put("content", turn.content());
        }
        root.put("temperature", properties.getTemperature());
        root.put("max_tokens", properties.getMaxTokens());
        root.put("stream", true);
        root.putObject("stream_options").put("include_usage", true);
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new ModelProviderException("构造模型请求失败", ex, false);
        }
    }

    private int estimatePromptTokens(ChatCompletionRequest request) {
        int total = 0;
        for (ChatTurn turn : request.messages()) {
            total += TokenEstimator.estimate(turn.content());
        }
        return total;
    }

    private String readErrorBody(HttpResponse<InputStream> response) {
        InputStream body = response.body();
        if (body == null) {
            return "";
        }
        try (InputStream input = body) {
            return new String(input.readNBytes(2048), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            return "";
        }
    }

    private ModelProviderException cancelled() {
        return new ModelProviderException("模型服务调用已取消", false);
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 关闭失败不影响主流程
        }
    }
}
