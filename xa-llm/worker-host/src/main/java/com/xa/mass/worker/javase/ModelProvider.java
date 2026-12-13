package com.xa.mass.worker.javase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

interface ModelProvider {
    String model();
    String providerId();
    Request request(Map<String, Object> input, String streamId) throws IOException;
    void read(Response response, SseDataReader.Sink sink) throws IOException;

    // Suppress even HTTP status follow-ups for potentially billable requests.
    static RequestBody once(String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new RequestBody() {
            @Override public boolean isOneShot() { return true; }
            @Override public MediaType contentType() { return MediaType.get("application/json; charset=utf-8"); }
            @Override public long contentLength() { return bytes.length; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(bytes); }
        };
    }
}
