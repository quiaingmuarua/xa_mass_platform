package com.xa.mass.llm.check;

import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicServiceException;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class Main {
    private static final Gson JSON = new Gson();

    private Main() {}

    static final class Failure extends RuntimeException {
        Failure(String category) { super(category); }
    }

    static final class Unavailable extends RuntimeException {
        Unavailable(String category) { super(category); }
    }

    static void require(boolean ok, String category) {
        if (!ok) throw new Failure(category);
    }

    static JsonObject read(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    static void write(Path path, JsonObject data) throws IOException {
        var tmp = Files.createTempFile(path.toAbsolutePath().getParent(), "result-", ".tmp");
        try {
            Files.writeString(tmp, JSON.toJson(data) + "\n");
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("--help")) {
            System.out.println("""
                    xa-llm-check check|tools --base-url https://HOST/api/v1/llm --model MODEL --key-file FILE --output JSON
                    check  Verify a streamed reply. No tool call is required.
                    tools  Verify one synthetic tool result and a final answer.
                    Exit 0 for pass, 1 for failure, 2 for invalid input or insufficient evidence.""");
            return;
        }
        System.exit(run(args));
    }

    static int run(String... args) {
        var report = new JsonObject();
        report.addProperty("passed", false);
        report.addProperty("stage", "arguments");
        Path output = null;
        int code = 2;
        try {
            if (args.length < 3 || args.length % 2 != 1) throw new Unavailable("arguments");
            var options = new HashMap<String, String>();
            for (int i = 1; i < args.length; i += 2) {
                if (args[i+1].isBlank() || options.put(args[i], args[i+1]) != null) throw new Unavailable("arguments");
            }
            boolean ci = args[0].equals("gateway-only");
            var required = ci ? Set.of("--work-dir", "--output")
                    : Set.of("--base-url", "--key-file", "--model", "--output");
            if (!Set.of("check", "tools", "gateway-only").contains(args[0]) || !options.keySet().equals(required))
                throw new Unavailable("arguments");
            var target = Path.of(options.get("--output"));
            if (!ci && Files.exists(target) && Files.isSameFile(target, Path.of(options.get("--key-file"))))
                throw new Unavailable("key_file_is_output");
            output = target;
            if (ci) {
                GatewayProof.run(Path.of(options.get("--work-dir")), report);
            } else {
                standalone(args[0], options, report);
            }
            report.addProperty("passed", true);
            report.addProperty("stage", "complete");
            code = 0;
        } catch (Unavailable e) {
            report.addProperty("failure", e.getMessage());
        } catch (Failure e) {
            report.addProperty("failure", e.getMessage());
            code = 1;
        } catch (AnthropicServiceException e) {
            report.addProperty("failure", "service");
            report.addProperty("httpStatus", e.statusCode());
            code = 1;
        } catch (AnthropicException e) {
            report.addProperty("failure", "sdk");
            code = 1;
        } catch (Exception e) {
            // SDK and parsing messages may include credentials or the complete response.
            report.addProperty("failure", "invalid_evidence_or_environment");
        }
        try {
            if (output != null) write(output, report);
        } catch (Exception e) {
            System.err.println("Cannot write result");
            return 2;
        }
        System.out.println(JSON.toJson(report));
        return code;
    }

    private static void standalone(String mode, Map<String, String> options, JsonObject report) throws IOException {
        var base = URI.create(options.get("--base-url"));
        if (!"https".equals(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) throw new Unavailable("base_url");
        var key = Files.readString(Path.of(options.get("--key-file"))).strip();
        if (key.isBlank() || key.chars().anyMatch(Character::isWhitespace)) throw new Unavailable("key_file");
        report.addProperty("stage", mode);
        report.addProperty("tools", "not_tested");
        report.addProperty("sdk", com.anthropic.core.Properties.getPackageVersion());
        try (var client = new Messages(base.toString(), key, options.get("--model"), headers -> {
            for (String name : Set.of("X-XA-Message-Id", "X-XA-Worker-Id")) {
                var values = headers.values(name);
                require(values.size() == 1 && !values.getFirst().isBlank(), "missing_route");
            }
        })) {
            if (mode.equals("check")) {
                var prompt = client.request("Reply with a short greeting.").build();
                Messages.answered(client.stream(prompt, text -> report.addProperty("firstText", true)));
                require(report.has("firstText"), "missing_text_delta");
            } else {
                report.addProperty("tools", "failed");
                try {
                    client.toolRoundTrip("test-value", false);
                    report.addProperty("tools", "passed");
                } catch (Unavailable e) {
                    report.addProperty("tools", "not_observed");
                    throw e;
                }
            }
        }
    }
}
