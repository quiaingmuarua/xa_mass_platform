package com.xa.mass.worker.javase;

import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

/** Offsets in the decoded original text. Other fields, including tool input, remain byte-for-byte intact. */
public final class MessagesModelToken {
    private static final JsonFactory JSON = JsonFactory.builder().build();
    private static final Pattern NAME = Pattern.compile("(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+(?:/(?![.]{1,2}(?:/|$))[a-zA-Z0-9_.-]+)*");
    final String model;
    final boolean streaming;
    private final int start, end;

    private MessagesModelToken(String model, boolean streaming, int start, int end) {
        this.model = model;
        this.streaming = streaming;
        this.start = start;
        this.end = end;
    }

    public static boolean validName(String name) {
        return name != null && name.length() <= 128 && NAME.matcher(name).matches();
    }

    public static MessagesModelToken read(String raw) {
        try (var parser = JSON.createParser(raw)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw invalid();
            String model = null;
            Boolean stream = null;
            int start = 0, end = 0;
            String name;
            while ((name = parser.nextName()) != null) {
                var token = parser.nextToken();
                if ("model".equals(name)) {
                    if (model != null || token != JsonToken.VALUE_STRING) throw invalid();
                    start = Math.toIntExact(parser.currentTokenLocation().getCharOffset());
                    model = parser.getString();
                    end = Math.toIntExact(parser.currentLocation().getCharOffset());
                    if (!validName(model)) throw invalid();
                } else if ("stream".equals(name)) {
                    if (stream != null || token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE) throw invalid();
                    stream = token == JsonToken.VALUE_TRUE;
                } else parser.skipChildren();
            }
            if (model == null || parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) throw invalid();
            return new MessagesModelToken(model, Boolean.TRUE.equals(stream), start, end);
        } catch (JacksonException malformed) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Messages model or stream");
    }

    // Both names are restricted ASCII, even when the original name used JSON escapes.
    public int byteDelta(String target) {
        return model.equals(target) ? 0 : target.length() + 2 - (end - start);
    }

    public String replace(String raw, String target) {
        if (model.equals(target)) return raw;
        if (!validName(target)) throw invalid();
        return new StringBuilder(raw.length() + byteDelta(target)).append(raw, 0, start)
                .append('"').append(target).append('"').append(raw, end, raw.length()).toString();
    }
}
