package com.xa.mass.shortsse;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import static com.xa.mass.shortsse.InferenceResponse.invalid;

/** Request-local order and identity checks. Retain identifiers, never tool arguments or reasoning. */
public final class ResponsesEvents {
    private record Item(String type, String id, String call) {
        static Item read(JsonNode node, boolean finished) {
            String type = required(node, "type");
            if (finished && node.hasNonNull("status") && !"completed".equals(required(node, "status")))
                throw invalid("sse_incomplete");
            boolean tool = switch (type) {
                case "message", "reasoning" -> false;
                case "function_call", "custom_tool_call", "tool_search_call" -> true;
                default -> throw invalid("sse_item");
            };
            if ("tool_search_call".equals(type) && !"client".equals(node.path("execution").asString("client")))
                throw invalid("sse_item");
            return new Item(type, required(node, "id"), tool ? required(node, "call_id") : null);
        }
    }

    private final ArrayList<Item> items = new ArrayList<>();
    private final Set<String> ids = new HashSet<>(), calls = new HashSet<>(), done = new HashSet<>();
    private String responseId;
    private long sequence = -1;
    boolean hold, completed, failed;

    private static String required(JsonNode obj, String field) {
        var value = obj.path(field);
        if (!value.isString() || value.asString().isBlank() || value.asString().length() > 256)
            throw invalid("sse_identity");
        return value.asString();
    }

    // Records already have normalized LF endings. Only a standalone transport trailer may
    // follow a validated completion. Never expose it as a Responses event or early EOF.
    private boolean trailer;
    JsonNode read(String raw, ObjectReader reader) {
        if ("data: [DONE]\n".equals(raw) || "data:[DONE]\n".equals(raw)) {
            if (!completed || trailer) throw invalid(completed ? "sse_after_stop" : "sse_incomplete");
            trailer = true;
            return null;
        }
        var event = InferenceResponse.payload(raw, reader, true);
        if (event != null) accept(event);
        return event;
    }

    private void accept(JsonNode event) {
        if (completed || failed) throw invalid("sse_after_stop");
        String type = required(event, "type");
        if ("error".equals(type)) { failed = true; return; }
        var number = event.path("sequence_number");
        if (!number.isIntegralNumber() || !number.canConvertToLong() || number.asLong() < 0
                || (sequence < 0 ? number.asLong() > 1 : number.asLong() != sequence + 1))
            throw invalid("sse_sequence");
        sequence = number.asLong();
        var response = event.path("response");
        if ("response.created".equals(type) || "response.in_progress".equals(type)) {
            // A snapshot before output starts must not carry an executable item or a raw upstream error.
            if (!"in_progress".equals(response.path("status").asString("")) || response.hasNonNull("error")
                    || response.hasNonNull("output") && (!response.get("output").isArray() || !response.get("output").isEmpty()))
                throw invalid("sse_order");
        }
        if ("response.created".equals(type)) {
            if (responseId != null) throw invalid("sse_order");
            responseId = required(response, "id");
            return;
        }
        if (responseId == null || response.isObject() && !responseId.equals(required(response, "id"))
                || event.has("response_id") && !responseId.equals(required(event, "response_id")))
            throw invalid("sse_identity");
        switch (type) {
            case "response.failed", "response.incomplete" -> failed = true;
            case "response.completed" -> {
                var output = response.path("output");
                if (!"completed".equals(response.path("status").asString("")) || response.hasNonNull("error")
                        || !output.isArray() || output.size() != items.size() || done.size() != items.size())
                    throw invalid("sse_incomplete");
                for (int i = 0; i < items.size(); i++)
                    if (!items.get(i).equals(Item.read(output.get(i), true))) throw invalid("sse_identity");
                completed = hold = true;
            }
            case "response.in_progress" -> {
                if (!items.isEmpty()) throw invalid("sse_order");
            }
            case "response.output_item.added" -> {
                Item item = Item.read(event.path("item"), false);
                if (index(event) != items.size() || items.size() == 1024 || !ids.add(item.id)
                        || item.call != null && !calls.add(item.call)) throw invalid("sse_order");
                items.add(item);
                // Codex can start a tool on output_item.done, before the terminal.
                if (item.call != null) hold = true;
            }
            case "response.output_item.done" -> {
                Item item = active(event);
                if (!item.equals(Item.read(event.path("item"), true))) throw invalid("sse_identity");
                done.add(item.id);
            }
            default -> {
                Item item = active(event);
                boolean permitted = switch (item.type) {
                    case "function_call" -> type.startsWith("response.function_call_arguments.");
                    case "custom_tool_call" -> type.startsWith("response.custom_tool_call_input.");
                    case "tool_search_call" -> type.startsWith("response.tool_search_call.");
                    case "reasoning" -> type.startsWith("response.reasoning_")
                            || type.startsWith("response.content_part.")
                            && "reasoning_text".equals(event.path("part").path("type").asString(""));
                    case "message" -> type.startsWith("response.content_part.") || type.startsWith("response.output_text.")
                            || type.startsWith("response.refusal.");
                    default -> false;
                };
                if (!permitted) throw invalid("sse_type");
            }
        }
    }

    private static int index(JsonNode event) {
        var n = event.path("output_index");
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < 0) throw invalid("sse_order");
        return n.asInt();
    }

    private Item active(JsonNode event) {
        int i = index(event);
        if (i >= items.size()) throw invalid("sse_order");
        var item = items.get(i);
        if (done.contains(item.id) || event.has("item_id") && !item.id.equals(required(event, "item_id"))
                || event.has("call_id") && !required(event, "call_id").equals(item.call))
            throw invalid("sse_identity");
        return item;
    }

    /** Explicit administrator probe only, after the Host has applied its 64 KiB response bound. */
    public static String verifyProbe(String body) {
        var check = new ResponsesEvents();
        var reader = InferenceResponse.reader(JsonMapper.shared());
        String model = null;
        var raw = body.replace("\r\n", "\n").replace('\r', '\n');
        int start = 0, end;
        while ((end = raw.indexOf("\n\n", start)) >= 0) {
            var event = check.read(raw.substring(start, end + 1), reader);
            start = end + 2;
            if (event == null) continue;
            if (check.completed) model = required(event.path("response"), "model");
        }
        if (!check.completed || !check.calls.isEmpty() || !raw.substring(start).isBlank())
            throw invalid("sse_incomplete");
        return model;
    }
}
