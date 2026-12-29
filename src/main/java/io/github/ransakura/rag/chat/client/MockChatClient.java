package io.github.ransakura.rag.chat.client;

import io.github.ransakura.rag.common.util.TokenEstimator;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.embedding.ModelProviderException;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 无需外部服务的确定性对话实现，用于本地验收与单测。
 * 有检索来源时回答固定包含 [1]；前 mockFailureCount 次调用模拟可重试失败。
 */
@Component
public class MockChatClient implements ChatClient {

    public static final String NAME = "mock";

    private final ChatProperties properties;
    private final AtomicInteger remainingFailures = new AtomicInteger(-1);

    public MockChatClient(ChatProperties properties) {
        this.properties = properties;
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
        simulateFailure();
        String answer = request.sourceCount() > 0
                ? "根据知识库检索到的资料，相关信息见引用来源。[1]"
                : properties.getRefusalText();
        int promptTokens = 0;
        for (ChatTurn turn : request.messages()) {
            promptTokens += TokenEstimator.estimate(turn.content());
        }
        int chunkSize = Math.max(1, properties.getMockChunkChars());
        long delay = Math.max(0, properties.getMockDelayMs());
        for (int start = 0; start < answer.length(); start += chunkSize) {
            checkCancelled(control);
            if (delay > 0) {
                sleep(delay);
            }
            checkCancelled(control);
            onDelta.accept(answer.substring(start, Math.min(answer.length(), start + chunkSize)));
        }
        String model = properties.getModel();
        return new ChatCompletionResult(
                answer,
                promptTokens,
                TokenEstimator.estimate(answer),
                model == null || model.isBlank() ? "mock-chat" : model
        );
    }

    private void simulateFailure() {
        if (remainingFailures.get() == -1) {
            remainingFailures.compareAndSet(-1, Math.max(0, properties.getMockFailureCount()));
        }
        while (true) {
            int current = remainingFailures.get();
            if (current <= 0) {
                return;
            }
            if (remainingFailures.compareAndSet(current, current - 1)) {
                throw new ModelProviderException("Mock 模型服务暂时不可用", true);
            }
        }
    }

    private void checkCancelled(ChatStreamControl control) {
        if (control != null && control.isCancelled()) {
            throw new ModelProviderException("模型服务调用已取消", false);
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException("模型服务调用被中断", ex, false);
        }
    }
}
