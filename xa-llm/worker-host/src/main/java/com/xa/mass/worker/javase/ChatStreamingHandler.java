package com.xa.mass.worker.javase;

import com.xa.mass.worker.execution.WorkerStreamExecution;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.OkHttpClient;

/** Only Chat knows which Provider fields may be observed. Never forward response or exception text. */
final class ChatStreamingHandler {
    private final ModelProvider provider;
    private final OkHttpClient http;

    ChatStreamingHandler(ModelProvider provider, OkHttpClient http) {
        this.provider = provider;
        // Messages can wait longer than OkHttp's default read timeout. The SDK cancels this
        // exact Call at the execution deadline, including while waiting for HTTP headers.
        this.http = provider instanceof MessagesProvider
                ? http.newBuilder().readTimeout(java.time.Duration.ZERO).build() : http;
    }

    void execute(Map<String, Object> input, WorkerStreamExecution execution) throws IOException {
        try {
            var call = http.newCall(provider.request(input, execution.streamId()));
            execution.onCancel(call::cancel);
            if (execution.isCancelled()) return;
            trace(execution, "upstream_started", null, null);
            try (var response = call.execute()) {
                trace(execution, "upstream_response", response.code(), null);
                provider.read(response, execution::emit);
            }
        } catch (IOException | RuntimeException failure) {
            String cause = switch (failure) {
                case ChatProviderClient.StreamFailure known -> known.cause;
                case ConnectException ignored -> "connect_failed";
                case InterruptedIOException ignored -> "upstream_timeout";
                case IOException ignored -> "upstream_io";
                default -> "worker_execution";
            };
            trace(execution, "worker_failure", null, cause);
            throw new ChatProviderClient.StreamFailure(cause);
        }
    }

    private void trace(WorkerStreamExecution execution, String stage, Integer status, String cause) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("stage", stage);
        if (provider.providerId() != null) fields.put("provider", provider.providerId());
        if (status != null) fields.put("status", status);
        if (cause != null) fields.put("cause", cause);
        execution.tryTrace(fields);
    }
}
