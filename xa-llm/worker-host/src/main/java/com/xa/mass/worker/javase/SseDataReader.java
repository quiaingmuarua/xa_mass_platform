package com.xa.mass.worker.javase;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Reads complete data events. Bound the input before decoding a line or accumulating an event. */
final class SseDataReader {
    static final int MAX_EVENT_BYTES = 32 * 1024;

    @FunctionalInterface
    interface Sink {
        void accept(String data) throws IOException;
    }

    static void read(InputStream input, Sink sink) throws IOException {
        var buffered = new BufferedInputStream(input);
        var line = new ByteArrayOutputStream();
        var data = new StringBuilder();
        var decoder = StandardCharsets.UTF_8.newDecoder();
        int eventBytes = 0;
        boolean hasData = false;
        boolean firstLine = true;
        boolean afterCr = false;

        for (int value; (value = buffered.read()) != -1;) {
            if (afterCr && value == '\n') {
                afterCr = false;
                continue;
            }
            afterCr = value == '\r';
            if (++eventBytes > MAX_EVENT_BYTES) {
                throw new IOException("Upstream SSE event exceeds its byte limit");
            }
            if (!afterCr && value != '\n') {
                line.write(value);
                continue;
            }
            String field = decoder.decode(ByteBuffer.wrap(line.toByteArray())).toString();
            line.reset();
            if (firstLine && field.startsWith("\uFEFF")) field = field.substring(1);
            firstLine = false;
            if (field.isEmpty()) {
                if (hasData) sink.accept(data.toString());
                data.setLength(0);
                hasData = false;
                eventBytes = 0;
            } else if (field.equals("data") || field.startsWith("data:")) {
                String part = field.length() <= 5 ? "" : field.substring(5);
                if (part.startsWith(" ")) part = part.substring(1);
                if (hasData) data.append('\n');
                data.append(part);
                hasData = true;
            }
        }
        if (line.size() != 0 || hasData) throw new IOException("Upstream SSE ended inside an event");
    }

    private SseDataReader() {}
}
