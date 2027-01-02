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
        var request = provider.videoRequest().tag(String.class, provider.videoRoute().modelMapping().get(model));
        if (provider.singleVideoLookup())
            return request.url(provider.videoRoute().endpoint().resolve("/v1/models").toString()).get().build();
        return request.url(HttpUrl.get(provider.videoRoute().endpoint()).newBuilder()
                        .addQueryParameter("page_num", "1").addQueryParameter("page_size", "1").build()).get().build();
    }

    Request request(Map<String, Object> input) throws IOException {
        if (!(input.get("model") instanceof String model) || !provider.models().contains(model))
            throw new IOException("video_model");
        var request = provider.videoRequest();
        if ("create".equals(input.get("operation")) && input.get("body") instanceof String body) {
            var token = MessagesModelToken.read(body);
            if (!token.model.equals(model)) throw new IOException("video_model");
            return request.post(MessagesProvider.once(token.replace(body, provider.videoRoute().modelMapping().get(model)))).build();
        }
        if (provider.singleVideoLookup() && !"lookup".equals(input.get("operation")))
            throw new IOException("video_operation");
        var url = HttpUrl.get(provider.videoRoute().endpoint()).newBuilder();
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

    static String reason(okhttp3.Response response) {
        // Never hand a free-form message, request ID, request body or arbitrary vendor code to a customer.
        String code = "";
        try {
            var document = com.google.gson.JsonParser.parseString(response.peekBody(16384).string());
            code = document.getAsJsonObject().getAsJsonObject("error").get("code").getAsString();
        } catch (RuntimeException | IOException ignored) { /* Status still proves explicit refusal. */ }
        if (code.startsWith("ModelNotOpen") || code.startsWith("InvalidEndpointOrModel")
                || code.startsWith("EndpointNotFound") || code.startsWith("ModelNotFound")
                || code.startsWith("InvalidModel") || code.startsWith("ModelAccessDenied"))
            return "video_model_unavailable";
        if (code.startsWith("AccountOverdue") || code.startsWith("InsufficientBalance")
                || code.startsWith("BalanceInsufficient") || code.startsWith("Arrearage")
                || code.startsWith("AccountNotFunded") || response.code() == 402)
            return "video_supply_balance";
        if (code.contains("SensitiveContent") || code.startsWith("ContentRisk")) return "video_content_rejected";
        return switch (response.code()) {
            case 400, 422 -> "video_parameter_rejected";
            case 401 -> "video_supply_auth";
            case 403 -> "video_supply_forbidden";
            case 404 -> "video_model_unavailable";
            case 429 -> "video_rate_limited";
            default -> "video_upstream_rejected";
        };
    }

    private void execute(Map<String, Object> input, WorkerStreamExecution execution) throws IOException {
        try {
            var call = http.newCall(request(input));
            execution.onCancel(call::cancel);
            if (execution.isCancelled()) return;
            try (var response = call.execute()) {
                String after = response.header("Retry-After", "");
                execution.emit(response.code() + "/" + (after.matches("[0-9]{1,9}") ? after : "0"));
                if (!response.isSuccessful()) {
                    if ("create".equals(input.get("operation")) && response.code() >= 400 && response.code() < 500)
                        execution.emit(reason(response));
                    return;
                }
                if ("delete".equals(input.get("operation"))) return;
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
