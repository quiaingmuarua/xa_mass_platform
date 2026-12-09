package com.xa.mass.worker.javase;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import okhttp3.Request;
import okhttp3.Response;

/** The source proof uses an upstream of literal SSE data events. */
public final class ShortSseWorker {
    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("Expected runtime, group, client key, upstream and ready file");
        var origin = URI.create(args[3]);
        if (!"http".equals(origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null
                || origin.getQuery() != null || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || origin.getPath().equals("/"))) {
            throw new IllegalArgumentException("Expected a fixture HTTP origin");
        }
        StreamingWorker.run(URI.create(args[0]), args[1], args[2], Path.of(args[4]), new StreamingWorker.Upstream() {
            public String event() { return "extension.worker.sse.proxy"; }
            public Request request(Map<String, Object> payload, String streamId) throws IOException {
                if (!(payload.get("source") instanceof String source) || !source.matches("[a-zA-Z0-9_-]{1,96}")) {
                    throw new IOException("Invalid fixture source");
                }
                return new Request.Builder().url(origin.resolve("/events/" + source).toString())
                        .header("Accept", "text/event-stream").header("X-Stream-Id", streamId).build();
            }
            public void read(Response response, SseDataReader.Sink sink) throws IOException {
                SseDataReader.read(response.body().byteStream(), sink);
            }
        });
    }
}
