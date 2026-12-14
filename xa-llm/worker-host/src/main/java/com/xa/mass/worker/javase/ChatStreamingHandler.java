package com.xa.mass.worker.javase;

import com.xa.mass.worker.execution.WorkerStreamExecution;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.util.Map;
import okhttp3.OkHttpClient;

/** Only Chat knows which Provider fields may be observed. Never forward response or exception text. */
final class ChatStreamingHandler {
    private final MessagesProvider provider;
    private final OkHttpClient http;

    ChatStreamingHandler(MessagesProvider provider, OkHttpClient http) {
        this.provider = provider;
        this.http = http;
    }

    void execute(Map<String, Object> input, WorkerStreamExecution execution) throws IOException {
        try {
            var call = http.newCall(provider.request(input, execution.streamId()));
            execution.onCancel(call::cancel);
            if (execution.isCancelled()) return;
            try (var response = call.execute()) {
                provider.read(response, execution::emit);
            }
        } catch (IOException | RuntimeException failure) {
            String cause = switch (failure) {
                case ConnectException ignored -> "connect_failed";
                case InterruptedIOException ignored -> "upstream_timeout";
                case IOException ignored -> "upstream_io";
                default -> "worker_execution";
            };
            throw new IOException(cause);
        }
    }
}
