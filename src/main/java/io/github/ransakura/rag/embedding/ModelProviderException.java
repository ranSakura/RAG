package io.github.ransakura.rag.embedding;

public class ModelProviderException extends RuntimeException {

    private final boolean retryable;

    public ModelProviderException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    public ModelProviderException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
