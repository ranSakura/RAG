package io.github.ransakura.rag.chat.client;

import java.util.ArrayList;
import java.util.List;

/**
 * 线程安全的取消控制；cancel 幂等，注册回调与取消之间存在并发竞争时仍保证回调执行一次。
 */
public final class AtomicChatStreamControl implements ChatStreamControl {

    private final List<Runnable> callbacks = new ArrayList<>();
    private boolean cancelled;

    @Override
    public synchronized boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void cancel() {
        List<Runnable> toRun;
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            toRun = new ArrayList<>(callbacks);
            callbacks.clear();
        }
        for (Runnable action : toRun) {
            runQuietly(action);
        }
    }

    @Override
    public void onCancel(Runnable action) {
        if (action == null) {
            return;
        }
        boolean runNow;
        synchronized (this) {
            runNow = cancelled;
            if (!runNow) {
                callbacks.add(action);
            }
        }
        if (runNow) {
            runQuietly(action);
        }
    }

    private void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (Exception ignored) {
            // 取消失败不应阻塞其他清理回调
        }
    }
}
