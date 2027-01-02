package com.xa.mass.worker.javase;

import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonToken;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/** Offsets in the decoded original text. Other fields, including tool input, remain byte-for-byte intact. */
public final class MessagesModelToken {
    private static final JsonFactory JSON = JsonFactory.builder().build();
    private static final JsonFactory INGRESS = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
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
        return read(raw, false, false);
    }

    public String model() { return model; }
    public boolean streaming() { return streaming; }

    /** Check the entire JSON stream once, without materializing message history or attachment strings. */
    public static MessagesModelToken readRequest(String raw) {
        return read(raw, true, false);
    }

    public static MessagesModelToken responses(String raw) {
        return read(raw, true, true);
    }

    private static MessagesModelToken read(String raw, boolean admission, boolean responses) {
        try (var parser = (admission ? INGRESS : JSON).createParser(raw)) {
            boolean messages = false, maxTokens = false, input = false, stateless = false;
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
                } else if (responses) {
                    switch (name) {
                        case "store" -> {
                            if (token != JsonToken.VALUE_FALSE) throw invalid();
                            stateless = true;
                        }
                        case "input" -> {
                            if (token == JsonToken.VALUE_STRING) input = !parser.getString().isBlank();
                            else input = items(parser, Envelope.INPUT);
                        }
                        case "tools" -> items(parser, Envelope.TOOL);
                        case "tool_choice" -> {
                            if (token == JsonToken.START_OBJECT) item(parser, Envelope.CHOICE);
                            else if (token != JsonToken.VALUE_STRING || !switch (parser.getString()) {
                                case "none", "auto", "required" -> true;
                                default -> false;
                            }) throw invalid();
                        }
                        case "max_output_tokens" -> {
                            if (token != JsonToken.VALUE_NUMBER_INT || parser.getLongValue() < 1) throw invalid();
                        }
                        case "service_tier" -> {
                            if (token != JsonToken.VALUE_STRING || !java.util.Set.of("default", "auto").contains(parser.getString()))
                                throw invalid();
                        }
                        case "instructions", "parallel_tool_calls", "include", "reasoning",
                             "text", "stream_options", "prompt_cache_key", "prompt_cache_options",
                             "prompt_cache_retention", "temperature", "top_p", "top_logprobs",
                             "client_metadata", "metadata", "safety_identifier", "user" -> parser.skipChildren();
                        default -> throw invalid(); // No stored state, background work or hosted operations.
                    }
                } else if (admission && "messages".equals(name)) {
                    if (token != JsonToken.START_ARRAY) throw invalid();
                    messages = true;
                    parser.skipChildren();
                } else if (admission && "max_tokens".equals(name)) {
                    if (token != JsonToken.VALUE_NUMBER_INT || parser.getLongValue() < 1) throw invalid();
                    maxTokens = true;
                } else parser.skipChildren();
            }
            if (responses) {
                if (!input || !stateless || !Boolean.TRUE.equals(stream)) throw invalid();
            } else if (admission && (!messages || !maxTokens)) throw invalid();
            if (model == null || parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) throw invalid();
            return new MessagesModelToken(model, Boolean.TRUE.equals(stream), start, end);
        } catch (JacksonException malformed) {
            throw invalid();
        }
    }

    // Only inspect protocol envelopes. Tool schemas, source text and encrypted reasoning are opaque.
    private enum Envelope { INPUT, TOOL, CHOICE, CONTENT }

    private static boolean items(JsonParser p, Envelope kind) {
        if (p.currentToken() != JsonToken.START_ARRAY) throw invalid();
        boolean any = false;
        while (p.nextToken() != JsonToken.END_ARRAY) {
            item(p, kind);
            any = true;
        }
        return any;
    }

    private static void item(JsonParser p, Envelope kind) {
        if (p.currentToken() != JsonToken.START_OBJECT) throw invalid();
        String type = "", execution = "";
        boolean role = false, content = false, tools = false;
        String field;
        while ((field = p.nextName()) != null) {
            var token = p.nextToken();
            if ("type".equals(field) || "execution".equals(field)) {
                if (token != JsonToken.VALUE_STRING) throw invalid();
                if ("type".equals(field)) type = p.getString();
                else execution = p.getString();
            } else if ("tools".equals(field)) {
                tools = items(p, Envelope.TOOL);
            } else if (kind == Envelope.INPUT && ("content".equals(field) || "output".equals(field))) {
                if (token != JsonToken.VALUE_STRING && token != JsonToken.START_ARRAY && token != JsonToken.VALUE_NULL)
                    throw invalid();
                boolean text = token == JsonToken.VALUE_STRING
                        || token == JsonToken.START_ARRAY && items(p, Envelope.CONTENT);
                if ("content".equals(field)) content = text;
                else if (!text) throw invalid();
            } else {
                if ("role".equals(field)) role = token == JsonToken.VALUE_STRING;
                p.skipChildren();
            }
        }
        boolean supported = switch (kind) {
            case TOOL, CHOICE -> switch (type) {
                case "function", "custom" -> true;
                case "namespace" -> kind == Envelope.TOOL && tools;
                case "allowed_tools" -> kind == Envelope.CHOICE && tools;
                case "tool_search" -> "client".equals(execution);
                default -> false;
            };
            case CONTENT -> switch (type) {
                case "input_text", "output_text", "reasoning_text", "refusal" -> true;
                default -> false;
            };
            case INPUT -> switch (type) {
                case "", "message" -> role && content;
                case "tool_search_call", "tool_search_output" -> "client".equals(execution);
                case "reasoning", "function_call", "function_call_output", "custom_tool_call",
                     "custom_tool_call_output" -> true;
                default -> false;
            };
        };
        if (!supported) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid inference request");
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
