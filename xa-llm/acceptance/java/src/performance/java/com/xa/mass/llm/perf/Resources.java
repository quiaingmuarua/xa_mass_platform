package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static com.xa.mass.llm.perf.Data.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Linux counters are read outside the request loop. Preserve simultaneously observed RSS. */
final class Resources implements AutoCloseable {
    record Sample(double time, Map<String, JsonObject> roles, Map<String, Long> machine) {}
    private final List<Sample> samples = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, JsonObject> heaps = new ConcurrentHashMap<>();
    private final List<Process> readers = new ArrayList<>();
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
    private final int ticks;
    private volatile Exception failed;
    private final Socket redis;
    private final BufferedReader replies;

    static Socket redis(int port) throws IOException {
        var socket = new Socket("127.0.0.1", port);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(4000);
        return socket;
    }

    static JsonObject calibrate(JsonObject inputs) throws Exception {
        double micros;
        try (var r = redis(URI.create(str(inputs, "redis")).getPort())) {
            var in = new BufferedReader(new InputStreamReader(r.getInputStream(), UTF_8));
            var ping = "PING\r\n".getBytes(UTF_8);
            double t = now();
            for (int i = 0; i < 5000; i++) {
                r.getOutputStream().write(ping);
                check("+PONG".equals(in.readLine()), "ping");
            }
            micros = (now() - t) * 200;
        }

        var path = Path.of(str(inputs, "scratch"), "calibrate");
        var lib = Path.of(str(inputs, "calibration"));
        var child = new ProcessBuilder("java", "-Xms256m", "-Xmx1g", "-XX:+ExitOnOutOfMemoryError", "-cp",
                lib + "/*", "com.xa.mass.integration.workercallperformance.WorkerCallPerformanceMain",
                "--phase=calibrate", "--output=" + path)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .start();
        try {
            check(child.waitFor(120, TimeUnit.SECONDS) && child.exitValue() == 0, "calibration_exit");
        } finally {
            stop(child);
        }

        var result = read(path.resolve("calibrate.json"));
        result.remove("phase");
        result.remove("status");
        result.addProperty("redisPingMicros", micros);
        try (var jars = Files.list(lib)) {
            var files = jars.filter(p -> p.getFileName().toString().contains("call-performance")).toList();
            check(files.size() == 1, "calibrator_identity");
            result.addProperty("calibrationJarSha256", digest(files.getFirst()));
        }

        return result;
    }

    private void trackHeap(String role, long pid) throws Exception {
        Process p = new ProcessBuilder("jstat", "-gc", Long.toString(pid), "1000")
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
        readers.add(p);
        Thread.startVirtualThread(() -> {
            try (var reader = p.inputReader()) {
                var fields = Arrays.asList(reader.readLine().trim().split("\\s+"));
                for (String line; (line = reader.readLine()) != null;) {
                    String[] vals = line.trim().split("\\s+");
                    try {
                        double used = 0;
                        for (String key : List.of("S0U", "S1U", "EU", "OU"))
                            used += Double.parseDouble(vals[fields.indexOf(key)]);
                        heaps.put(role,
                                obj("heapKiB", used, "gcCount",
                                        Long.parseLong(vals[fields.indexOf("YGC")])
                                                + Long.parseLong(vals[fields.indexOf("FGC")]),
                                        "gcSeconds", Double.parseDouble(vals[fields.indexOf("GCT")])));
                    } catch (NumberFormatException ignored) { /* A collector can omit a field. */
                    }
                }
            } catch (Exception e) {
                if (!sampler.isShutdown())
                    failed = e;
            }
        });
    }

    Resources(JsonObject pids, int port, Path output) throws Exception {
        var conf = new ProcessBuilder("getconf", "CLK_TCK").start();
        ticks = Integer.parseInt(conf.inputReader().readLine());
        check(conf.waitFor() == 0, "clock_ticks");
        redis = redis(port);
        replies = new BufferedReader(new InputStreamReader(redis.getInputStream(), UTF_8));
        try {
            for (String name : pids.keySet())
                if (name.equals("runtime") || name.startsWith("host-"))
                    trackHeap(name, pids.get(name).getAsLong());
            sampler.scheduleAtFixedRate(() -> {
                try {
                    Map<String, JsonObject> roles = new TreeMap<>();
                    double t = now();
                    for (String name : pids.keySet())
                        roles.put(name, process(name, pids.get(name).getAsLong()));
                    roles.put("redis", redisStats());
                    Sample sample = new Sample(t, roles, machine());
                    samples.add(sample);
                    append(output.resolve("resources.jsonl"), sample);
                } catch (Exception e) {
                    failed = e;
                }
            }, 0, 1, TimeUnit.SECONDS);
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    private JsonObject process(String role, long pid) throws IOException {
        Path proc = Path.of("/proc/" + pid);
        String stat = Files.readString(proc.resolve("stat"));
        String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        long fds;
        try (var stream = Files.list(proc.resolve("fd"))) {
            fds = stream.count();
        }

        long rss = 0;
        for (String line : Files.readAllLines(proc.resolve("status")))
            if (line.startsWith("VmRSS:"))
                rss = Long.parseLong(line.split("\\s+")[1]) * 1024;
        int threads = Integer.parseInt(fields[17]);
        check(threads < 1024 && fds < 8192 && rss > 0, "process_sample");
        var row = obj("cpuSeconds", (Long.parseLong(fields[11]) + Long.parseLong(fields[12])) / (double) ticks,
                "rssBytes", rss, "openFileDescriptors", fds, "nativeThreads", threads);
        var heap = heaps.get(role);
        if (heap != null)
            heap.entrySet().forEach(e -> row.add(e.getKey(), e.getValue()));
        return row;
    }

    private JsonObject redisStats() throws IOException {
        redis.getOutputStream().write("INFO\r\n".getBytes(UTF_8));
        int n = Integer.parseInt(replies.readLine().substring(1));
        check(n > 0 && n < 1048576, "redis_info");
        char[] chars = new char[n + 2];
        for (int i = 0; i < chars.length;) {
            int bytes = replies.read(chars, i, chars.length - i);
            if (bytes < 0)
                throw new EOFException();
            i += bytes;
        }

        var values = new Properties();
        values.load(new StringReader(new String(chars)));
        return obj("cpuSeconds",
                Double.parseDouble(values.getProperty("used_cpu_sys"))
                        + Double.parseDouble(values.getProperty("used_cpu_user")),
                "rssBytes", Long.parseLong(values.getProperty("used_memory_rss")), "commands",
                Long.parseLong(values.getProperty("total_commands_processed")), "usedMemory",
                Long.parseLong(values.getProperty("used_memory")), "clients",
                Long.parseLong(values.getProperty("connected_clients")));
    }

    private static Map<String, Long> machine() throws IOException {
        Map<String, Long> out = new TreeMap<>();
        for (String line : Files.readAllLines(Path.of("/proc/vmstat")))
            if (line.startsWith("pswp"))
                out.put(line.split(" ")[0], Long.valueOf(line.split(" ")[1]));
        String[] cpu = Files.readAllLines(Path.of("/proc/stat")).getFirst().split("\\s+");
        long total = 0;
        for (int i = 1; i <= 8; i++)
            total += Long.parseLong(cpu[i]);
        out.put("total", total);
        out.put("idle", Long.parseLong(cpu[4]) + Long.parseLong(cpu[5]));
        for (String file : List.of("snmp", "netstat")) {
            var lines = Files.readAllLines(Path.of("/proc/net/" + file));
            for (int i = 0; i + 1 < lines.size(); i += 2) {
                if (!lines.get(i).startsWith("Tcp"))
                    continue;
                var keys = lines.get(i).split(" ");
                var values = lines.get(i + 1).split(" ");
                for (int j = 1; j < keys.length; j++)
                    if (keys[j].matches(
                                "RetransSegs|OutSegs|InErrs|TCP.*Retrans.*|TCPTimeouts|ListenDrops|ListenOverflows|TCPZeroWindowDrop|TCPRcvQDrop"))
                        out.put(keys[j], Long.parseLong(values[j]));
            }
        }

        return out;
    }

    JsonObject measure(double start, double end, JsonObject idle, double useful, int finished, boolean strict) {
        check(failed == null, "sampler_failed");
        List<Sample> rows;
        synchronized (samples) {
            rows = samples.stream().filter(s -> s.time >= start && s.time < end).toList();
        }

        return analyze(rows, end - start, idle, useful, finished, strict);
    }

    static JsonObject analyze(
            List<Sample> rows, double seconds, JsonObject idle, double useful, int finished, boolean strict) {
        if (rows.size() < 2) {
            check(!strict, "missing_samples");
            return obj();
        }

        double gap = 0;
        for (int i = 1; i < rows.size(); i++)
            gap = Math.max(gap, rows.get(i).time - rows.get(i - 1).time);
        check(!strict || gap <= 3 && rows.size() >= seconds * .8, "sample_coverage");
        Sample lo = rows.getFirst(), hi = rows.getLast();
        double span = hi.time - lo.time;
        check(span > 0, "sample_time");
        var roles = obj();
        double cores = 0;
        var platform = new HashSet<String>();
        for (String name : lo.roles.keySet()) {
            var a = lo.roles.get(name);
            var b = hi.roles.get(name);
            double cost = round((d(b, "cpuSeconds") - d(a, "cpuSeconds")) / span, 5);
            var row = obj("cpuCores", cost, "endRssMiB", round(d(b, "rssBytes") / 1048576, 2));
            for (String key : List.of(
                         "rssBytes", "nativeThreads", "openFileDescriptors", "clients", "heapKiB", "usedMemory")) {
                var max = rows.stream()
                                  .map(s -> s.roles.get(name))
                                  .filter(v -> v.has(key))
                                  .mapToDouble(v -> d(v, key))
                                  .max();
                if (key.equals("rssBytes"))
                    row.addProperty("peakRssMiB", round(max.orElseThrow() / 1048576, 2));
                else if (max.isPresent())
                    row.addProperty(key, max.getAsDouble());
            }
            for (String key : List.of("commands", "gcCount", "gcSeconds"))
                if (a.has(key) && b.has(key))
                    row.addProperty(key, d(b, key) - d(a, key));
            roles.add(name, row);
            if (name.equals("runtime") || name.startsWith("host-") || name.startsWith("nginx")
                    || name.equals("redis")) {
                platform.add(name);
                cores += cost;
            }
        }

        double peak =
                rows.stream()
                        .mapToDouble(s -> platform.stream().mapToDouble(n -> d(s.roles.get(n), "rssBytes")).sum())
                        .max()
                        .orElseThrow();
        var changes = new TreeMap<String, Long>();
        hi.machine.forEach((k, v) -> changes.put(k, v - lo.machine.get(k)));
        boolean swap = changes.get("pswpin") != 0 || changes.get("pswpout") != 0;
        double ops = d(roles.getAsJsonObject("redis"), "commands") / span;
        var result = obj("roles", roles, "sampleSeconds", span, "samples", rows.size(), "maxGap", gap,
                "swapChanged", swap, "platformCores", cores, "simultaneousPeakMiB", peak / 1048576, "redisOps",
                ops, "network", changes, "machineBusy",
                1 - changes.get("idle") / (double) Math.max(1, changes.get("total")));
        for (String field : List.of("nativeThreads", "openFileDescriptors")) {
            var max = rows.stream()
                              .mapToDouble(row
                                      -> row.roles.entrySet()
                                                 .stream()
                                                 .filter(e -> e.getKey().startsWith("host-"))
                                                 .mapToDouble(e -> d(e.getValue(), field))
                                                 .sum())
                              .max()
                              .orElseThrow();
            result.addProperty("fleetPeak_" + field, max);
        }

        if (idle != null && idle.has("platformCores")) {
            for (String name : platform) {
                var item = roles.getAsJsonObject(name);
                item.add("cpuMsPerStop",
                        JSON.toJsonTree(finished == 0 ? null : d(item, "cpuCores") * seconds * 1000 / finished));
            }
            for (String key : List.of("perTask", "perEffectiveSecond")) {
                double n = key.equals("perTask") ? finished : useful;
                result.add(key,
                        n == 0 ? JsonNull.INSTANCE
                               : obj("cpuMs", cores * seconds * 1000 / n, "extraCpuMs",
                                       (cores - d(idle, "platformCores")) * seconds * 1000 / n, "redisCommands",
                                       ops * seconds / n, "extraRedisCommands",
                                       (ops - d(idle, "redisOps")) * seconds / n));
            }
        }

        return result;
    }

    void timeline(List<JsonObject> bins, double start, double end) {
        synchronized (samples) {
            for (int i = 1; i < samples.size(); i++) {
                var hi = samples.get(i);
                var lo = samples.get(i - 1);
                if (hi.time < start || hi.time >= end)
                    continue;
                double span = hi.time - lo.time, rss = 0;
                var cores = obj();
                for (String role : hi.roles.keySet()) {
                    var r = hi.roles.get(role);
                    cores.addProperty(role, (d(r, "cpuSeconds") - d(lo.roles.get(role), "cpuSeconds")) / span);
                    if (role.equals("runtime") || role.startsWith("nginx") || role.equals("redis")
                            || role.startsWith("host-"))
                        rss += d(r, "rssBytes");
                }
                bins.get((int) (hi.time - start))
                        .add("resources",
                                obj("span", span, "cores", cores, "platformRssMiB", rss / 1048576, "redisCommands",
                                        d(hi.roles.get("redis"), "commands")
                                                - d(lo.roles.get("redis"), "commands")));
            }
        }
    }

    public void close() throws Exception {
        sampler.shutdown();
        try {
            check(sampler.awaitTermination(6, TimeUnit.SECONDS), "sampler_exit");
        } finally {
            redis.close();
            for (Process reader : readers)
                stop(reader);
        }

        check(failed == null, "sampler_failed");
    }
}
