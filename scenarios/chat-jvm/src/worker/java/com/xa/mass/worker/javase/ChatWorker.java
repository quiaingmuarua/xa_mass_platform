package com.xa.mass.worker.javase;

import com.xa.mass.workerdelivery.json.Jsons;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Preview Chat Host. The private model credentials never enter Worker registration or a Task. */
public final class ChatWorker implements StreamingWorker.Upstream {
    private final URI endpoint;
    private final String model;
    private final String key;

    private ChatWorker(Map<String, Object> settings) {
        this.endpoint = URI.create(required(settings, "endpoint"));
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
                || endpoint.getUserInfo() != null || endpoint.getFragment() != null || endpoint.getQuery() != null
                || !"/v1/chat/completions".equals(endpoint.getPath())) {
            throw new IllegalArgumentException("Expected the local Preview completions endpoint");
        }
        model = required(settings, "model");
        key = required(settings, "apiKey");
    }

    private static String required(Map<String, Object> input, String name) {
        if (!(input.get(name) instanceof String value) || value.isBlank()) {
            throw new IllegalArgumentException("Missing Worker setting: " + name);
        }
        return value;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected Runtime, client key, private config and ready file");
        var upstream = new ChatWorker(Jsons.parseObject(Files.readString(Path.of(args[2]))));
        StreamingWorker.run(URI.create(args[0]), "chat-workers", args[1], Path.of(args[3]), upstream);
    }

    @Override public String event() { return "extension.worker.chat.turn"; }

    @Override public Request request(Map<String, Object> payload, String streamId) throws IOException {
        if (!(payload.get("messages") instanceof List<?> messages) || messages.isEmpty()) {
            throw new IOException("Missing bound chat input");
        }
        String body = Jsons.toJson(Map.of("model", model, "stream", true, "messages", messages));
        return new Request.Builder().url(endpoint.toString()).header("Authorization", "Bearer " + key)
                .header("Accept", "text/event-stream").header("X-Stream-Id", streamId)
                .post(RequestBody.create(body, MediaType.get("application/json; charset=utf-8"))).build();
    }

    @Override public void read(Response response, SseDataReader.Sink sink) throws IOException {
        boolean[] complete = {false};
        SseDataReader.read(response.body().byteStream(), event -> {
            if (complete[0]) throw new IOException("Unexpected event after completion");
            if (event.equals("[DONE]")) { complete[0] = true; return; }
            var record = Jsons.parseObject(event);
            if (!(record.get("choices") instanceof List<?> choices) || choices.size() != 1
                    || !(choices.get(0) instanceof Map<?, ?> choice) || !(choice.get("delta") instanceof Map<?, ?> delta)) {
                throw new IOException("Invalid completion event");
            }
            Object content = delta.get("content");
            if (content instanceof String text) {
                if (!text.isEmpty()) sink.accept(text);
            } else if (content != null) throw new IOException("Invalid completion text");
        });
        if (!complete[0]) throw new IOException("Incomplete upstream completion");
    }
}
