package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Origins implements AutoCloseable {
    private final Process child;
    private final BufferedReader reader;
    private final PrintWriter writer;
    final JsonObject urls;
    private double offset;
    double uncertainty;
    long pid() { return child.pid(); }

    Origins(JsonObject definitions) throws Exception {
        child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(), "-Xmx512m",
                "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"),
                OriginServer.class.getName())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        reader = child.inputReader(UTF_8);
        writer = new PrintWriter(child.outputWriter(UTF_8), true);
        try {
            writer.println(JSON.toJson(definitions));
            urls = parse(line(now() + 40));
            offset = clock(now() + 10);
        } catch (Exception e) {
            stop(child);
            throw e;
        }
    }

    private String line(double deadline) throws Exception {
        while (!reader.ready()) {
            check(child.isAlive() && now() < deadline, "origin_timeout");
            Thread.sleep(1);
        }

        String s = reader.readLine();
        check(s != null && !s.equals("invalid"), "origin_invalid");
        return s;
    }
    // Estimate the offset from the tightest round trip. Bound error before comparing VM clocks.
    private double clock(double deadline) throws Exception {
        double best = Double.MAX_VALUE, diff = 0;
        for (int i = 0; i < 12; i++) {
            double a = now();
            writer.println("clock");
            while (!reader.ready()) {
                check(now() < deadline && child.isAlive(), "clock_timeout");
                Thread.onSpinWait();
            }
            double remote = Double.parseDouble(reader.readLine());
            double b = now();
            if (b - a < best) {
                best = b - a;
                diff = (a + b) / 2 - remote;
            }
        }

        uncertainty = Math.max(uncertainty, best / 2);
        check(best < .002, "clock_uncertain");
        return diff;
    }

    Map<String, OriginServer.Observation> collect(double deadline) throws Exception {
        double next = clock(deadline);
        check(Math.abs(next - offset) < .001, "clock_drift");
        Map<String, OriginServer.Observation> result = new HashMap<>();
        for (;;) {
            writer.println("collect");
            String n = line(deadline);
            if (n.equals("busy")) {
                Thread.sleep(100);
                continue;
            }
            for (int i = Integer.parseInt(n); i > 0; i--) {
                var row = JSON.fromJson(line(deadline), OriginServer.Observation.class);
                row.align(offset);
                check(result.put(row.cid, row) == null, "duplicate_origin");
            }
            offset = next;
            return result;
        }
    }
    @Override
    public void close() throws Exception {
        writer.println("stop");
        try {
            check(child.waitFor(5, TimeUnit.SECONDS) && child.exitValue() == 0, "origin_exit");
        } finally {
            stop(child);
        }
    }
}
