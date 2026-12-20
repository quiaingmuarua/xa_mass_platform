package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.util.concurrent.*;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Stage handoffs on the launcher's private pipe. No per-request operations. */
final class Bridge {
    private final BufferedReader input = new BufferedReader(new InputStreamReader(System.in, UTF_8));
    private int sequence;
    JsonObject ask(String action, JsonObject args) throws Exception {
        args.addProperty("sequence", ++sequence);
        args.addProperty("action", action);
        System.out.println(JSON.toJson(args));
        System.out.flush();
        var response = new FutureTask<>(input::readLine);
        Thread.startVirtualThread(response);
        JsonObject result = parse(response.get(action.equals("start") ? 1100 : 180, TimeUnit.SECONDS));
        check(num(result, "sequence") == sequence, "handoff_identity");
        return result.getAsJsonObject("data");
    }
}
