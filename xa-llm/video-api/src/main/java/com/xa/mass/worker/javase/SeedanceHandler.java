package com.xa.mass.worker.javase;

import com.xa.mass.worker.execution.WorkerEventParameterResolvers;
import com.xa.mass.worker.execution.WorkerStreamDefinition;
import com.xa.mass.worker.execution.WorkerStreamExecution;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** One short, private HTTP exchange. No vendor polling, client-controlled paths or billable retries here. */
final class SeedanceHandler {
    private static final int MAX_RESPONSE = 1024 * 1024;
    private final MessagesProvider provider;
    private final OkHttpClient http;

    SeedanceHandler(MessagesProvider provider, OkHttpClient http) {
        this.provider = provider;
        this.http = ManagedOrigin.singleGet(http, 30);
    }

    WorkerStreamDefinition<?> definition() {
        return WorkerStreamDefinition.extension("chat.turn", WorkerEventParameterResolvers.jsonMap(), this::execute);
    }

    static Request probe(MessagesProvider provider, String model) {
        return provider.videoRequest().tag(String.class, provider.channel.modelMapping.get(model))
                .url(HttpUrl.get(provider.channel.endpoint).newBuilder()
                        .addQueryParameter("page_num", "1").addQueryParameter("page_size", "1").build()).get().build();
    }

    Request request(Map<String, Object> input) throws IOException {
        if (!(input.get("model") instanceof String model) || !provider.models().contains(model))
            throw new IOException("video_model");
        var request = provider.videoRequest();
        if ("create".equals(input.get("operation")) && input.get("body") instanceof String body) {
            var token = MessagesModelToken.read(body);
            if (!token.model.equals(model)) throw new IOException("video_model");
            return request.post(MessagesProvider.once(token.replace(body, provider.channel.modelMapping.get(model)))).build();
        }
        var url = HttpUrl.get(provider.channel.endpoint).newBuilder();
        if ("batch".equals(input.get("operation")) && input.get("ids") instanceof List<?> ids &&
                !ids.isEmpty() && ids.size() <= 20) {
            url.addQueryParameter("page_num", "1").addQueryParameter("page_size", Integer.toString(ids.size()));
            for (var id : ids) url.addQueryParameter("filter.task_ids", taskId(id));
            return request.url(url.build()).get().build();
        }
        request.url(url.addPathSegment(taskId(input.get("id"))).build());
        if ("lookup".equals(input.get("operation"))) return request.get().build();
        if ("delete".equals(input.get("operation"))) return request.delete().build();
        throw new IOException("video_operation");
    }

    private static String taskId(Object id) throws IOException {
        if (id instanceof String text && text.matches("[a-zA-Z0-9_-]{1,160}")) return text;
        throw new IOException("video_id");
    }

    private void execute(Map<String, Object> input, WorkerStreamExecution execution) throws IOException {
        try {
            var call = http.newCall(request(input));
            execution.onCancel(call::cancel);
            if (execution.isCancelled()) return;
            try (var response = call.execute()) {
                String after = response.header("Retry-After", "");
                execution.emit(response.code() + "/" + (after.matches("[0-9]{1,9}") ? after : "0"));
                if (!response.isSuccessful() || "delete".equals(input.get("operation"))) return;
                if (!response.header("Content-Type", "").split(";")[0].trim().equalsIgnoreCase("application/json")
                        || response.body().source().request(MAX_RESPONSE + 1L))
                    throw new IOException("video_response");
                String data = StandardCharsets.UTF_8.newDecoder().decode(
                        java.nio.ByteBuffer.wrap(response.body().bytes())).toString();
                for (int next = 0; next < data.length();) {
                    int end = Math.min(data.length(), next + 8192);
                    if (Character.isHighSurrogate(data.charAt(end - 1))) end--;
                    execution.emit(data.substring(next, end));
                    next = end;
                }
            }
        } catch (RuntimeException | IOException failed) {
            // Upstream error bodies, URLs, user input and exception messages can all contain secrets.
            throw new IOException("video_exchange");
        }
    }
}
