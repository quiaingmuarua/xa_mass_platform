package com.xa.mass.llm.check;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.Headers;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.*;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.xa.mass.llm.check.Main.require;

/** The deployed consumer and the candidate proof use the same native Messages calls. */
final class Messages implements AutoCloseable {
    private final AnthropicClient client;
    private final Consumer<Headers> headers;
    private final String model;

    Messages(String base, String key, String model, Consumer<Headers> headers) {
        this(base, key, model, headers, Duration.ofSeconds(75));
    }

    Messages(String base, String key, String model, Consumer<Headers> headers, Duration timeout) {
        this.model = model;
        this.headers = headers;
        client = AnthropicOkHttpClient.builder().baseUrl(base).authToken(key)
                .maxRetries(0).timeout(timeout).build();
    }

    MessageCreateParams.Builder request(String prompt) {
        return MessageCreateParams.builder().model(model).maxTokens(256).addUserMessage(prompt);
    }

    Message json(MessageCreateParams params) {
        try (var response = client.messages().withRawResponse().create(params)) {
            headers.accept(response.headers());
            return response.parse();
        }
    }

    Message stream(MessageCreateParams params, Consumer<String> onFirstText) {
        return read(params, onFirstText, false, () -> {});
    }

    void cancelAfterText(MessageCreateParams params) {
        require(read(params, text -> require(text.equals("首段"), "cancel_prefix"), true, () -> {}) == null, "cancel_missing_prefix");
    }

    Message read(MessageCreateParams params, Consumer<String> onFirstText, boolean cancel, Runnable blockComplete) {
        try (var response = client.messages().withRawResponse().createStreaming(params)) {
            headers.accept(response.headers());
            var accumulator = MessageAccumulator.create();
            boolean started = false, stopped = false, first = true;
            try (var stream = response.parse()) {
                var events = stream.stream().iterator();
                while (events.hasNext()) {
                    var event = events.next();
                    require(!stopped && (started ? !event.isMessageStart() : event.isMessageStart()), "event_order");
                    started = true;
                    accumulator.accumulate(event);
                    if (event.isContentBlockStop()) blockComplete.run();
                    stopped = event.isMessageStop();
                    if (first && event.isContentBlockDelta()) {
                        var delta = event.asContentBlockDelta().delta();
                        if (delta.isText() && !delta.asText().text().isEmpty()) {
                            first = false;
                            onFirstText.accept(delta.asText().text());
                            // Close immediately. The SDK filters ping events, so another read may block.
                            if (cancel) return null;
                        }
                    }
                }
                require(stopped, "missing_message_stop");
                var message = accumulator.message();
                require(message.stopReason().isPresent(), "missing_stop_reason");
                return message;
            }
        }
    }

    static void answered(Message message) {
        require(message.stopReason().filter(StopReason.END_TURN::equals).isPresent(), "incomplete_answer");
        require(message.content().stream().anyMatch(b -> b.isText() && !b.asText().text().isBlank()),
                "missing_answer");
    }

    private MessageCreateParams.Builder tools(String prompt, boolean fixture) {
        var tool = Tool.builder().name("read");
        var schema = Tool.InputSchema.builder();
        if (!fixture) {
            tool.description("Return the test value for item number 1.");
            schema.putAdditionalProperty("properties", JsonValue.from(
                    Map.of("n", Map.of("type", "integer", "enum", List.of(1)))))
                    .putAdditionalProperty("required", JsonValue.from(List.of("n")));
        }
        var request = request(prompt).maxTokens(2048).addTool(tool.inputSchema(schema.build()).build());
        if (fixture) {
            request.systemOfTextBlockParams(List.of(TextBlockParam.builder().text("Fixture system")
                            .cacheControl(CacheControlEphemeral.builder().build()).build()))
                    .thinking(ThinkingConfigEnabled.builder().budgetTokens(1024).build());
        }
        return request;
    }

    Message toolRoundTrip(String result, boolean fixture) {
        String prompt = fixture ? "tool" : "Call read with n=1, then report the returned test value.";
        var initial = tools(prompt, fixture).toolChoice(ToolChoiceAuto.builder().build());
        if (fixture) {
            initial.putAdditionalHeader("anthropic-beta", "fixture").putAdditionalQueryParam("beta", "true")
                    .putAdditionalBodyProperty("fixture_extension", JsonValue.from(Map.of("v", 29)));
        }
        var message = stream(initial.build(), text -> {});
        var calls = message.content().stream().filter(ContentBlock::isToolUse).map(ContentBlock::asToolUse).toList();
        if (!fixture && calls.isEmpty() && message.stopReason().orElseThrow().equals(StopReason.END_TURN)) {
            answered(message);
            throw new Main.Unavailable("tool_not_observed");
        }
        require(message.stopReason().orElseThrow().equals(StopReason.TOOL_USE) && calls.size() == 1, "tool_missing");
        var call = calls.getFirst();
        require(!call.id().isBlank() && call.name().equals("read")
                && call._input().equals(JsonValue.from(Map.of("n", 1))), "unexpected_tool");
        // A fixed value only. The model cannot select a file or invoke an executable.
        var reply = ToolResultBlockParam.builder().toolUseId(call.id()).content(result).build();
        answered(json(tools(prompt, fixture).addMessage(message)
                .addUserMessageOfContentBlockParams(List.of(ContentBlockParam.ofToolResult(reply))).build()));
        return message;
    }

    @Override public void close() {
        client.close();
    }
}
