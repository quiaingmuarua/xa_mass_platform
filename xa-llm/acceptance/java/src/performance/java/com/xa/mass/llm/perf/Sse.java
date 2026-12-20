package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;

/** The event delimiter, JSON type and final stop are independent assertions. */
final class Sse {
    static JsonObject read(InputStream source, Attempt r, Socket pressure) throws Exception {
        var decoder = StandardCharsets.UTF_8.newDecoder();
        var input = new BufferedReader(new InputStreamReader(source, decoder));
        var parser = new Sse(r);
        String event = null;
        StringBuilder data = new StringBuilder();
        for (String line; (line = input.readLine()) != null;) {
            if (line.startsWith("event:"))
                event = line.substring(6).trim();
            if (line.startsWith("data:")) {
                if (!data.isEmpty())
                    data.append('\n');
                data.append(line.substring(5).stripLeading());
                check(data.length() <= 262144, "frame_limit");
            }
            if (!line.isEmpty())
                continue;
            if (!data.isEmpty()) {
                var body = parse(data.toString());
                check(event != null && event.equals(str(body, "type")), "event_type");
                if (!parser.accept(event, body, pressure))
                    return null;
            }
            event = null;
            data.setLength(0);
        }

        if (r.stop == 0)
            return null;
        check(event == null && data.isEmpty(), "trailing_event");
        return parser.finish();
    }

    private final Attempt r;
    private final Profile p;
    private JsonObject block;
    private final StringBuilder payload = new StringBuilder();
    Sse(Attempt r) {
        this.r = r;
        p = r.profile;
    }

    boolean accept(String event, JsonObject body, Socket pressure) throws Exception {
        if (event.equals("ping"))
            return true;
        check(r.stop == 0, "after_stop");
        if (event.equals("error")) {
            r.outcome = "sse_error";
            return false;
        }

        int i = r.events++;
        if (event.startsWith("content_block_"))
            check(num(body, "index") == 0, "block_index");
        if (i == 0) {
            check(event.equals("message_start"), "message_start");
            var message = body.getAsJsonObject("message");
            check(str(message, "model").equals(r.model) && str(message, "id").equals("msg_" + r.cid)
                            && str(message, "role").equals("assistant") && str(message, "type").equals("message"),
                    "identity");
        } else if (i == 1) {
            check(event.equals("content_block_start"), "block_start");
            block = body.getAsJsonObject("content_block");
            check(p.block(r.cid).equals(block), "block_shape");
        } else if (i < 2 + p.count()) {
            check(event.equals("content_block_delta"), "delta_order");
            double now = now();
            if (r.first == 0)
                r.first = now;
            else
                r.gap = Math.max(r.gap, now - r.last);
            r.last = now;
            var delta = body.getAsJsonObject("delta");
            String piece = str(delta, p.tools() ? "partial_json" : "text");
            check(str(delta, "type").equals(p.tools() ? "input_json_delta" : "text_delta")
                            && piece.equals(p.fragment(r.cid, i - 2)),
                    "delta_content");
            r.bytes += piece.length();
            if (p.tools() || r.session != null)
                payload.append(piece);
            if (r.interrupt || r.mode.equals("cancel")) {
                r.close = now();
                r.outcome = r.interrupt ? "interrupted" : "cancel";
                return false;
            }
            if (r.mode.equals("stall") || r.mode.equals("slow")) {
                Thread.sleep(r.mode.equals("stall") ? 12000 : 120);
                if (r.mode.equals("stall") || now() - r.first >= 12) {
                    if (pressure != null && !pressure.isClosed()) {
                        r.buffer = pressure.getReceiveBufferSize();
                        r.received = pressure.getInputStream().available();
                    }
                    r.close = now();
                    r.outcome = r.mode + "_close";
                    return false;
                }
            }
        } else if (i == p.count() + 2)
            check(event.equals("content_block_stop"), "block_stop");
        else if (i == p.count() + 3)
            check(event.equals("message_delta")
                            && str(body.getAsJsonObject("delta"), "stop_reason")
                                       .equals(p.tools() ? "tool_use" : "end_turn"),
                    "stop_reason");
        else {
            check(event.equals("message_stop") && i == p.count() + 4, "message_stop");
            r.stop = now();
        }

        return true;
    }

    JsonObject finish() {
        check(r.stop != 0 && r.events == p.count() + 5, "missing_stop");
        if (p.tools())
            block.add("input", parse(payload.toString()));
        else if (r.session != null)
            block.addProperty("text", payload.toString());
        r.outcome = "complete";
        return block;
    }
}
