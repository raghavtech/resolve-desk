package com.resolvedesk.ollama;

/** Sees every JSON chat call made on the current thread while it is registered, for the AI specialist's trace. */
@FunctionalInterface
public interface LlmCallListener {
    /**
     * @param reply the raw reply, or null when the call failed
     * @param error why the call failed, or null
     */
    void call(String model, String system, String user, int maxTokens, String reply, long millis, String error);
}
