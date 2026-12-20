package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A private child JVM. Each Provider has its own port, credential and occupancy. */
final class OriginServer implements AutoCloseable {
    static final class Observation {
        String cid, provider, model, outcome = "failed";
        int input, concurrent, events, deltas, bytes;
        double at, first, last, end, lag, block;
        void align(double offset) {
            at += offset;
            end += offset;
            if (first != 0)
                first += offset;
            if (last != 0)
                last += offset;
        }
    }

    private final Map<String, Observation> calls = new ConcurrentHashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicBoolean invalid = new AtomicBoolean();
    private final List<ServerSocket> sockets = new ArrayList<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    JsonObject listen(JsonObject config) throws IOException {
        var ports = obj();
        for (String name : config.keySet()) {
            var setup = config.getAsJsonObject(name);
            var models = new HashSet<String>();
            setup.getAsJsonArray("models").forEach(m -> models.add(m.getAsString()));
            var socket = new ServerSocket(0, 2048, InetAddress.getByName("127.0.0.1"));
            var seats = new AtomicInteger();
            sockets.add(socket);
            ports.addProperty(name, "http://127.0.0.1:" + socket.getLocalPort());
            threads.submit(() -> {
                try {
                    while (!socket.isClosed()) {
                        Socket client = socket.accept();
                        active.incrementAndGet();
                        threads.submit(() -> serve(client, name, models, str(setup, "key"), seats));
                    }
                } catch (IOException e) {
                    if (!socket.isClosed())
                        invalid.set(true);
                }
            });
        }

        return ports;
    }

    private void serve(Socket client, String name, Set<String> models, String key, AtomicInteger seats) {
        Observation row = null;
        try (client) {
            client.setSoTimeout(8000);
            client.setTcpNoDelay(true);
            var in = new BufferedInputStream(client.getInputStream());
            var out = new BufferedOutputStream(client.getOutputStream());
            String first = line(in);
            check(first.startsWith("POST /v1/messages "), "origin_path");
            Map<String, String> headers = new HashMap<>();
            for (String h; !(h = line(in)).isEmpty();) {
                int at = h.indexOf(':');
                check(at > 0 && headers.size() < 100, "origin_header");
                headers.put(h.substring(0, at).toLowerCase(Locale.ROOT), h.substring(at + 1).trim());
            }
            int length = Integer.parseInt(headers.get("content-length"));
            check(length > 0 && length <= 262144 && ("Bearer " + key).equals(headers.get("authorization"))
                            && !headers.containsKey("x-api-key"),
                    "origin_auth");
            byte[] data = in.readNBytes(length);
            if (data.length != length)
                throw new EOFException();
            var body = parse(new String(data, UTF_8));
            double at = now();
            String model = str(body, "model"), cid, mode = "normal";
            var messages = body.getAsJsonArray("messages");
            Profile profile;
            if (body.has("metadata")) {
                cid = str(body.getAsJsonObject("metadata"), "user_id");
                profile = profile(cid);
                verifyHistory(cid, messages);
            } else {
                String[] parts = str(messages.get(0).getAsJsonObject(), "content").split(":", 4);
                cid = parts[0];
                mode = parts[2];
                profile = PROFILES.get(parts[1]);
            }
            check(profile != null && models.contains(model) && yes(body, "stream"), "origin_model");
            var record = new Observation();
            record.cid = cid;
            record.provider = name;
            record.model = model;
            record.input = length;
            record.at = at;
            check(calls.putIfAbsent(cid, record) == null, "duplicate_origin");
            row = record;
            row.concurrent = seats.incrementAndGet();
            if (mode.equals("reject")) {
                out.write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                  .getBytes(UTF_8));
                out.flush();
                row.outcome = "rejected";
            } else {
                client.setSoTimeout(65000);
                var sender = Thread.currentThread();
                var departure = threads.submit(() -> {
                    try {
                        in.read();
                    } catch (IOException ignored) {
                    }
                    if (!client.isClosed())
                        sender.interrupt();
                });
                try {
                    stream(out, row, profile);
                    row.outcome = "complete";
                } finally {
                    client.close();
                    departure.cancel(true);
                }
            }
        } catch (IOException | InterruptedException e) {
            if (row != null)
                row.outcome = "disconnected";
        } catch (RuntimeException e) {
            invalid.set(true);
        } finally {
            if (row != null) {
                row.end = now();
                seats.decrementAndGet();
            }
            active.decrementAndGet();
        }
    }

    static String line(InputStream input) throws IOException {
        var s = new StringBuilder();
        while (s.length() < 8192) {
            int ch = input.read();
            if (ch < 0)
                throw new EOFException();
            if (ch == '\n')
                return s.toString();
            if (ch != '\r')
                s.append((char) ch);
        }

        throw new Failure("header_too_large");
    }

    static void frame(OutputStream out, Observation row, String type, JsonObject values) throws IOException {
        var event = obj("type", type);
        values.entrySet().forEach(e -> event.add(e.getKey(), e.getValue()));
        byte[] chunk = ("event: " + type + "\ndata: " + JSON.toJson(event) + "\n\n").getBytes(UTF_8);
        out.write(chunk);
        row.bytes += chunk.length;
        row.events++;
    }

    static void stream(OutputStream out, Observation row, Profile p) throws IOException, InterruptedException {
        out.write(
                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: text/event-stream\r\n\r\n".getBytes(UTF_8));
        frame(out, row, "message_start",
                obj("message",
                        obj("id", "msg_" + row.cid, "model", row.model, "type", "message", "role", "assistant",
                                "content", List.of(), "stop_reason", null, "stop_sequence", null, "usage",
                                obj("input_tokens", 1, "output_tokens", 0))));
        var block = p.tools() ? obj("type", "tool_use", "name", p.tool(), "input", obj(), "id", "tool_" + row.cid)
                              : p.block(row.cid);
        frame(out, row, "content_block_start", obj("index", 0, "content_block", block));
        out.flush();
        for (int i = 0; i < p.count(); i++) {
            double due = row.at + p.first() / 1000 + i / (double) p.hz();
            String piece = p.fragment(row.cid, i);
            until(due);
            var delta = p.tools() ? obj("type", "input_json_delta", "partial_json", piece)
                                  : obj("type", "text_delta", "text", piece);
            frame(out, row, "content_block_delta", obj("index", 0, "delta", delta));
            double sent = now();
            if (i == 0)
                row.first = sent;
            row.last = sent;
            row.deltas++;
            row.lag = Math.max(row.lag, sent - due);
            out.flush();
            row.block = Math.max(row.block, now() - sent);
        }

        until(row.at + p.duration() / 1000);
        frame(out, row, "content_block_stop", obj("index", 0));
        frame(out, row, "message_delta",
                obj("delta", obj("stop_reason", p.tools() ? "tool_use" : "end_turn", "stop_sequence", null),
                        "usage", obj("output_tokens", p.count())));
        frame(out, row, "message_stop", obj());
        out.flush();
    }

    public void close() throws IOException {
        for (var s : sockets)
            s.close();
        threads.shutdownNow();
    }

    public static void main(String[] args) throws Exception {
        var in = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        var out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(System.out, UTF_8)));
        try (var server = new OriginServer()) {
            out.println(JSON.toJson(server.listen(parse(in.readLine()))));
            out.flush();
            for (String cmd; (cmd = in.readLine()) != null;) {
                if (cmd.equals("stop"))
                    break;
                if (cmd.equals("clock"))
                    out.println(now());
                else if (server.invalid.get())
                    out.println("invalid");
                else if (server.active.get() != 0)
                    out.println("busy");
                else {
                    out.println(server.calls.size());
                    for (var row : server.calls.values())
                        out.println(JSON.toJson(row));
                    server.calls.clear();
                }
                out.flush();
            }
        }
    }
}
