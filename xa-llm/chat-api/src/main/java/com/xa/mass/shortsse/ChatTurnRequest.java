package com.xa.mass.shortsse;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;

@Schema(description = "Current user input preceded by up to eight completed user/assistant pairs. The combined text limit is 32 KiB of UTF-8.")
public record ChatTurnRequest(
        @Schema(description = "Model ID from the Chat catalog. Omit to use the catalog default.") String model,
        @ArraySchema(minItems = 1, maxItems = 17, schema = @Schema(implementation = Message.class))
        List<Message> messages) {
    public record Message(@Schema(allowableValues = {"user", "assistant"}) String role,
                          @Schema(description = "Plain text. Each user message is at most 4 KiB of UTF-8.") String content) {}

    static ChatTurnRequest parse(tools.jackson.databind.JsonNode root) {
        if (root == null || !root.isObject() || !root.path("messages").isArray()
                || root.path("messages").size() > 17) throw invalid();
        var model = root.get("model");
        if (root.size() != (model == null ? 1 : 2) || (model != null && !model.isString())) throw invalid();
        var messages = new ArrayList<Message>();
        for (var row : root.path("messages")) {
            if (!row.isObject() || row.size() != 2 || !row.path("role").isString() || !row.path("content").isString())
                throw invalid();
            messages.add(new Message(row.get("role").stringValue(), row.get("content").stringValue()));
        }
        return new ChatTurnRequest(model == null ? null : model.stringValue(), messages);
    }

    List<Map<String, String>> checkedMessages() {
        if (messages == null || messages.isEmpty() || messages.size() > 17 || messages.size() % 2 == 0)
            throw invalid();
        var copy = new ArrayList<Map<String, String>>(messages.size());
        int bytes = 0;
        for (int i = 0; i < messages.size(); i++) {
            var message = messages.get(i);
            boolean user = i % 2 == 0;
            if (message == null || !(user ? "user" : "assistant").equals(message.role())
                    || message.content() == null || message.content().isBlank()) throw invalid();
            int length = message.content().getBytes(StandardCharsets.UTF_8).length;
            bytes += length;
            if ((user && length > 4096) || bytes > 32768) throw invalid();
            copy.add(Map.of("role", message.role(), "content", message.content()));
        }
        return List.copyOf(copy);
    }

    static ServerException invalid() {
        return new ServerException(ServerErrorCode.MALFORMED_REQUEST, "chat.turn", null, null);
    }
}
