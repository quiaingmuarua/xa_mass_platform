package com.xa.mass.llm.check;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static com.xa.mass.llm.check.Main.require;
import static com.xa.mass.llm.check.RepairOrigin.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

/** The origin can prescribe tools but cannot edit the workspace. Only the actual CLI runs commands. */
final class CodexTask {
    interface Cooldown { void apply(String host, boolean stop) throws Exception; }
    private record Call(String phase, String seat, int tokens) {}
    private static final Gson JSON = new Gson();
    private static final String CLI_VERSION = "0.180.0";
    private static final String FOLLOW_UP = "Which test verified that fix?";
    private static final String TEST = "python3 -B -m unittest";
    private static final String READ = "cat pagination.py; " + TEST;
    private static final String EDIT = """
            *** Begin Patch
            *** Update File: pagination.py
            @@
            -    return %s
            +    return %s
            *** End Patch
            """.formatted(OLD, FIX);

    private final Path work, project;
    private final JsonObject input;
    private final Consumer<String> stage;
    private final Cooldown cool;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile JsonObject routes;
    private volatile String error;
    private final boolean repair;
    final java.util.concurrent.CountDownLatch textReceived = new java.util.concurrent.CountDownLatch(1);

    CodexTask(Path work, JsonObject input, Consumer<String> stage, Cooldown cool) throws Exception {
        this.work = work;
        this.project = work.resolve("codex-project");
        this.input = input;
        this.stage = stage;
        this.cool = cool;
        repair = value("deployment").equals("repair");
    }

    int count() { return calls.size(); }
    private String value(String key) { return input.get(key).getAsString(); }
    private String marker(String key) { return input.getAsJsonObject("markers").get(key).getAsString(); }
    void routes(JsonObject routes) { this.routes = routes; }

    void exercise(JsonObject supply) throws Exception {
        routes(supply);
        stage.accept("codex-original");
        RepairTask.judge(input, project, false);
        var file = project.resolve(FILE);
        String original = Files.readString(file);
        runCli(false);
        require(count() == 1, count() == 0 ? "codex_no_request" : "codex_replay");
        require(original.equals(Files.readString(file)), "codex_truncated_edit");
        runCli(true);
        stage.accept("codex-oracle");
        RepairTask.judge(input, project, true);
        require(Files.readString(file).equals(original.replace(OLD, FIX)), "codex_edit");
    }

    private void runCli(boolean fix) throws Exception {
        stage.accept(fix ? "codex-repair" : "codex-truncation");
        boolean container = input.has("codexContainer");
        var home = Files.createTempDirectory(work, "codex-");
        String state = fix ? "/state/fix" : "/state/control";
        var cli = new ProcessBuilder().directory(project.toFile());
        var env = cli.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CONTEXT"));
        if (container) {
            cli.command("docker", "exec", value("codexContainer"), "/codex", "--version");
        } else {
            env.put("HOME", home.toString());
            env.put("CODEX_HOME", home.toString());
            env.put("SSL_CERT_FILE", value("ca"));
            env.put("CODEX_CA_CERTIFICATE", value("ca"));
            cli.command(value("codex"), "--version");
        }
        var version = cli.start();
        require(version.waitFor(10, SECONDS) && version.exitValue() == 0 &&
                ("codex-cli " + CLI_VERSION).equals(version.inputReader().readLine()), "codex_version");
        String config = """
                model = "%s"
                model_provider = "xa-llm"
                model_catalog_json = "%s"
                check_for_update_on_startup = false
                model_context_window = 65536
                model_auto_compact_token_limit = 30000
                compact_prompt = "Summarize the edit and the next test. %s"
                [agents]
                enabled = false
                [shell_environment_policy]
                exclude = ["XA_LLM_API_KEY"]
                [model_providers.xa-llm]
                name = "XA LLM"
                base_url = "%s/api/v1/llm/v1"
                env_key = "XA_LLM_API_KEY"
                wire_api = "responses"
                supports_websockets = false
                request_max_retries = 0
                stream_max_retries = 0
                [model_providers.xa-llm.capabilities]
                remote_compaction = "unsupported"
                """.formatted(value("model"), container ? "/models.json" : work.resolve("models.json"), marker("session"), value("url"));
        env.put("XA_LLM_API_KEY", routes.get("token").getAsString());
        var command = new ArrayList<String>();
        if (container) {
            // The outer sandbox has no network, privileges, repo, Docker socket or writable files outside
            // the disposable task and tmpfs. Do not require nested user namespaces on hosted Linux.
            command.addAll(List.of("docker", "exec", "-i", "-e", "XA_LLM_API_KEY", "-e", "CODEX_HOME=" + state,
                    value("codexContainer"), "sh", "-ec",
                    "mkdir -p \"$CODEX_HOME\"; cat > \"$CODEX_HOME/config.toml\"; exec /codex \"$@\"", "codex"));
        } else {
            Files.writeString(home.resolve("config.toml"),config);
            command.add(value("codex"));
        }
        command.addAll(List.of("exec", "--skip-git-repo-check",
                "--sandbox", container ? "danger-full-access" : "workspace-write", "--web-search", "disabled", "--json"));
        if (!fix) command.add("--ephemeral");
        command.add((fix ? "Fix pagination.py " : "Draft edit ") + value("input"));
        invoke(cli, command, container ? config : null, fix ? marker("answer") : null);
        if (fix) {
            stage.accept("codex-follow-up");
            command.removeLast();
            command.addAll(List.of("resume", "--last", FOLLOW_UP));
            invoke(cli, command, container ? config : null, marker("answer") + "-resumed");
        }
    }

    private void invoke(ProcessBuilder cli, List<String> command, String config, String expected) throws Exception {
        var process = cli.command(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var readers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var answer = readers.submit(() -> {
                boolean seen = false;
                try (var lines = process.inputReader(UTF_8)) {
                    for (String line; (line = lines.readLine()) != null;) {
                        var event = JsonParser.parseString(line).getAsJsonObject();
                        if (!"item.completed".equals(event.get("type").getAsString())) continue;
                        var item = event.getAsJsonObject("item");
                        if ("agent_message".equals(item.get("type").getAsString()))
                            seen = expected != null && item.get("text").getAsString().contains(expected);
                    }
                }
                return seen;
            });
            try (var stdin = process.getOutputStream()) {
                if (config != null) stdin.write(config.getBytes(UTF_8));
            }
            if (!process.waitFor(70, SECONDS)) {
                process.destroyForcibly();
                throw new Main.Unavailable("codex_timeout");
            }
            if (error != null) throw new Main.Failure(error);
            if (expected == null) require(process.exitValue() != 0, "codex_accepted_truncation");
            else {
                require(process.exitValue() == 0, "codex_exit");
                require(answer.get(3, SECONDS), "codex_final_answer");
            }
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String result(JsonArray items, String id) {
        for (var entry : items) {
            var item = entry.getAsJsonObject();
            if (item.has("call_id") && id.equals(item.get("call_id").getAsString())
                    && item.get("type").getAsString().equals(id.equals("edit") ? "custom_tool_call_output" : "function_call_output"))
                return item.get("output").toString();
        }
        throw new Main.Failure("codex_missing_" + id);
    }

    void handle(HttpExchange exchange) {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            require(exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().toString().equals("/v1/responses")
                    && !headers.containsKey("cookie") && !headers.containsKey("x-api-key")
                    && !headers.containsKey("thread-id") && !headers.containsKey("anthropic-version"), "responses_headers");
            String seat = routes.getAsJsonObject("credentials").entrySet().stream()
                    .filter(e -> ("Bearer " + e.getValue().getAsString()).equals(headers.getFirst("authorization")))
                    .map(Map.Entry::getKey).findFirst().orElseThrow(() -> new Main.Failure("responses_credential"));
            var body = JsonParser.parseString(new String(exchange.getRequestBody().readAllBytes(), UTF_8)).getAsJsonObject();
            require(body.get("model").getAsString().equals("upstream/" + value("model"))
                    && body.get("stream").getAsBoolean() && !body.get("store").getAsBoolean(), "responses_mapping");
            String phase = !repair ? "smoke" : switch (calls.size()) {
                case 0 -> "truncate";
                case 1 -> "read";
                case 2 -> "edit";
                case 3 -> "compact";
                case 4 -> "test";
                case 5 -> "answer";
                case 6 -> "follow-up";
                default -> throw new Main.Failure("codex_replay");
            };
            if (repair) checkHistory(body, phase, seat);
            int tokens = phase.equals("edit") ? 44000 : 1100;
            calls.add(new Call(phase, seat, tokens));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var out = exchange.getResponseBody()) {
                write(out, phase, tokens);
            }
        } catch (Exception e) {
            error = e instanceof Main.Failure ? e.getMessage() : "responses_origin";
        }
    }

    private void checkHistory(JsonObject body, String phase, String seat) throws Exception {
        var items = body.getAsJsonArray("input");
        String text = items.toString();
        switch (phase) {
            case "truncate" -> require(text.contains("Draft edit " + value("input")), "codex_draft");
            case "read" -> {
                require(text.contains("Fix pagination.py " + value("input")), "codex_prompt");
                // Retire the first seat during its already bound read. Only its peer can take the edit.
                cool.apply(host(seat), true);
            }
            case "edit" -> {
                var read = result(items, "read");
                require(read.contains(OLD) && read.contains("FAILED"), "codex_read_and_reproduce");
                require(body.get("tools").toString().contains("\"apply_patch\""), "codex_patch_tool");
                require(!seat.equals(calls.get(1).seat), "codex_no_borrow");
                cool.apply(host(calls.get(1).seat), false);
            }
            case "compact" -> require(text.contains(marker("session")) && result(items, "edit").contains(FILE),
                    "codex_compact_input");
            case "test" -> require(text.contains(marker("tool")) && !text.contains(OLD), "codex_compacted_history");
            case "answer" -> require(result(items, "test").contains("OK"), "codex_public_test");
            case "follow-up" -> require(text.contains(FOLLOW_UP) && text.contains(marker("answer"))
                    && result(items, "test").contains("OK"), "codex_resumed_context");
        }
        if (!phase.equals("compact"))
            require(body.has("tools") && body.get("tools").toString().contains("\"exec_command\""), "codex_tools_" + phase);
    }

    private String host(String seat) { return repair ? "repair-" + seat.charAt(0) : "messages-proof"; }

    private static void send(OutputStream out, String type, int sequence, Map<String,Object> fields) throws IOException {
        var body = new LinkedHashMap<>(fields);
        body.put("type", type);
        body.put("sequence_number", sequence);
        var bytes = ("event: " + type + "\ndata: " + JSON.toJson(body) + "\n\n").getBytes(UTF_8);
        out.write(bytes);
        out.flush();
    }

    private void write(OutputStream out, String phase, int tokens) throws IOException {
        String id = "resp_" + phase;
        var response = new LinkedHashMap<String,Object>();
        response.put("object","response");
        response.put("id",id);
        response.put("model", "reported");
        response.put("status","in_progress");
        response.put("output",List.of());
        send(out, "response.created", 0, Map.of("response", response));
        String command = switch(phase) {
            case "read" -> READ;
            case "truncate", "edit" -> EDIT;
            case "test" -> TEST;
            default -> null;
        };
        var item = new LinkedHashMap<String,Object>();
        String itemId = "item_" + phase;
        item.put("id",itemId);
        item.put("status","in_progress");
        boolean patch = EDIT.equals(command);
        item.put("type",command == null ? "message" : patch ? "custom_tool_call" : "function_call");
        if (command == null) {
            item.put("role","assistant");
            item.put("content",List.of());
        } else {
            item.put("name",patch ? "apply_patch" : "exec_command");
            item.put("call_id",phase);
            item.put(patch ? "input" : "arguments","");
        }
        send(out, "response.output_item.added", 1, Map.of("output_index",0,"item",item));
        int seq = 2;
        if (command != null) {
            String field = patch ? "input" : "arguments";
            String event = patch ? "response.custom_tool_call_input" : "response.function_call_arguments";
            String args = patch ? command : JSON.toJson(Map.of("cmd", command, "login", false, "yield_time_ms", 5000));
            for (var part : List.of(args.substring(0, 9), args.substring(9)))
                send(out,event+".delta",seq++, Map.of("item_id", itemId,"output_index",0,"delta",part));
            item.put(field,args);
            send(out, event+".done",seq++, Map.of("item_id",itemId,"output_index",0,field,args));
        } else {
            String text = switch(phase) {
                case "compact" -> "The edit was applied. Run the public tests. " + marker("tool");
                case "answer" -> "Verified. " + marker("answer");
                case "follow-up" -> TEST + " passed. " + marker("answer") + "-resumed";
                default -> "Responses ready.";
            };
            send(out, "response.output_text.delta",seq++, Map.of("item_id", itemId,"output_index",0,"content_index",0,"delta",text));
            if (!repair) {
                try { require(textReceived.await(8, SECONDS), "buffered_responses"); }
                catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new IOException("stream_interrupted");
                }
            }
            item.put("content", List.of(Map.of("type","output_text","text",text,"annotations",List.of())));
        }
        item.put("status","completed");
        send(out,"response.output_item.done",seq++, Map.of("output_index",0,"item",item));
        if (phase.equals("truncate")) return;
        response.put("output",List.of(item));
        response.put("status","completed");
        response.put("usage",Map.of("input_tokens",tokens,"output_tokens",50,"total_tokens",tokens+50,
                "input_tokens_details",Map.of("cached_tokens",100),"output_tokens_details",Map.of("reasoning_tokens",20)));
        send(out,"response.completed",seq,Map.of("response",response));
    }

    void verify(JsonArray rows, JsonObject proof) {
        if (error != null) throw new Main.Failure(error);
        require(count() == (repair ? 7 : 1) && rows.size() == count(), "responses_count");
        Set<String> ids = new HashSet<>();
        var placements = new JsonArray();
        proof.add("placements", placements);
        boolean returned = false;
        for (int i = 0; i < count(); i++) {
            var row = rows.get(rows.size()-1-i).getAsJsonObject();
            var call = calls.get(i);
            boolean ok = !call.phase.equals("truncate");
            require(row.get("entrypoint").getAsString().equals("responses") && row.get("submitted").getAsBoolean()
                    && ids.add(row.get("messageId").getAsString()) && row.get("userId").getAsString().equals("consumer")
                    && row.get("model").getAsString().equals(value("model"))
                    && row.get("upstreamRequestModel").getAsString().equals("upstream/" + value("model"))
                    && row.get("workerId").equals(routes.getAsJsonObject("workers").get(call.seat))
                    && row.get("provider").getAsString().equals(host(call.seat)+"/p3")
                    && row.get("actualApiProvider").getAsString().equals("responses"), "responses_placement");
            require(row.get("outcome").getAsString().equals("completed") == ok
                    && row.get("terminalWritten").getAsBoolean() == ok, "responses_delivery");
            var placement = new JsonObject();
            placement.addProperty("phase", call.phase);
            placement.addProperty("seat", call.seat);
            placement.add("selection", row.get("selection"));
            placement.add("preferred", row.get("preferredProvider"));
            placements.add(placement);
            if (repair) {
                // Tool completion and the next POST can race the previous Worker's return to Ready.
                // Independently match every selection to the credential and the original preference.
                var selection = row.get("selection").getAsString();
                if (i <= 1) require("initial".equals(selection), "codex_first");
                else {
                    String home = calls.get(1).seat;
                    boolean onHome = call.seat.equals(home);
                    require((onHome ? "reused" : "borrowed").equals(selection)
                            && (host(home) + "/p3").equals(row.get("preferredProvider").getAsString()),
                            "codex_placement_" + call.phase);
                    if (i == 2) require(!onHome, "codex_borrow");
                    else returned |= onHome;
                }
            }
            if (ok) {
                var usage = row.getAsJsonObject("tokens");
                require(row.get("receiptVerified").getAsBoolean() && usage.get("input").getAsInt() == call.tokens-100
                        && usage.get("output").getAsInt() == 50 && usage.get("cacheRead").getAsInt() == 100, "responses_tokens");
            }
        }
        Evidence.privateData(rows.toString(), input);
        require(!repair || returned, "codex_return");
        proof.addProperty("protocolIsolation", true);
        proof.addProperty("verified", true);
        proof.addProperty("upstreamCalls", count());
        proof.addProperty("usageRows", rows.size());
        if (!repair) proof.addProperty("earlyText", textReceived.getCount() == 0);
        if (repair) {
            proof.addProperty("codex", CLI_VERSION);
            proof.addProperty("truncationRejected", true);
            proof.addProperty("applyPatch", true);
            proof.addProperty("borrowedAndReturned", true);
            proof.addProperty("compacted", true);
            proof.addProperty("resumed", true);
            proof.addProperty("independentTests", true);
        }
    }
}
