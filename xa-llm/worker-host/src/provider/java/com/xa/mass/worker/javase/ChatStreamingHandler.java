package com.xa.mass.worker.javase;

import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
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

    private final Calls calls;

    ChatStreamingHandler(MessagesProvider provider, OkHttpClient http, Calls calls) {
        this.calls = calls;
        this.provider = provider;
        this.http = http;
    }

    WorkerStreamDefinition<?> definition() {
        return WorkerStreamDefinition.extension("chat.turn", WorkerEventParameterResolvers.jsonMap(), this::execute);
    }

    void execute(Map<String, Object> input, WorkerStreamExecution execution) throws IOException {
        try {
            var call = http.newCall(provider.request(input, execution.streamId()));
            execution.onCancel(call::cancel);
            if (execution.isCancelled()) return;
            calls.start();
            boolean completed = false;
            int status = 0;
            try {
                try (var response = call.execute()) {
                    status = response.code();
                    provider.read(response, execution::emit);
                }
                completed = status == 200;
            } finally {
                calls.finish(completed, execution.isCancelled(), status);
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

    /** One Provider in one process. Measures local HTTP calls, not committed XA Mass results. */
    static final class Calls {
        private long started, active, peak, completed, failed, cancelled, throttled;

        private synchronized void start() {
            started++;
            peak = Math.max(peak, ++active);
        }

        private synchronized void finish(boolean success, boolean aborted, int status) {
            active--;
            if (status == 429) throttled++;
            if (aborted) cancelled++;
            else if (success) completed++;
            else failed++;
        }

        synchronized Map<String, Long> snapshot() {
            return Map.of("startedCalls", started, "activeCalls", active, "peakActiveCalls", peak,
                    "completedCalls", completed, "failedCalls", failed, "cancelledCalls", cancelled,
                    "upstream429", throttled);
        }
    }
}
