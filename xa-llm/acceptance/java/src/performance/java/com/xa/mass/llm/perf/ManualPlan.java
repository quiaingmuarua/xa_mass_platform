package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.util.*;
import java.util.function.*;
import static com.xa.mass.llm.perf.Data.*;
import static com.xa.mass.llm.perf.Workload.*;
import com.xa.mass.llm.perf.Generator.Load;

/** Manual presets select workloads on the same generator. */
final class ManualPlan {
    record Case(String name, int seats, List<Load> loads, int warm, int seconds, int reps, int percent,
            boolean recovery) {
        Case(String name, int seats, Load load) {
            this(name, seats, List.of(load), 30, 60, 3, 0, false);
        }

        String group() {
            return seats + "/" + direct() + "/" + mixed() + "/" + name.equals("default-ingress");
        }

        boolean direct() {
            return name.startsWith("direct-");
        }

        boolean mixed() {
            return name.startsWith("shared-") || name.equals("smoke-competition");
        }

        World.Plan plan(boolean diagnostics) {
            var topology = mixed() ? pair(12, 4, true) : Map.of("primary", new World.Supply(seats, A));
            return new World.Plan(topology,
                    name.equals("default-ingress") ? obj() : CONFIG.getAsJsonObject("ingress"), null, null, false,
                    diagnostics);
        }
    }

    static Map<String, World.Supply> pair(int left, int right, boolean shared) {
        var result = new LinkedHashMap<String, World.Supply>();
        result.put("left", shared ? new World.Supply(left, A, B) : new World.Supply(left, A));
        result.put("right", shared ? new World.Supply(right, B, C) : new World.Supply(right, B));
        return result;
    }

    static List<Load> competition(int n, String profile) {
        return List.of(new Load("A", A, "short", 0, 4, "normal", 0, false),
                new Load("C", C, "short", 0, 2, "normal", 0, false),
                new Load("B", B, profile, n, 0, "normal", 0, false));
    }

    static List<Case> baseline(boolean smoke) {
        if (smoke)
            return List.of(new Case("direct-smoke", 8, List.of(Load.closed(16, "short")), 2, 5, 1, 0, false),
                    new Case("smoke", 8,
                            List.of(Load.closed(4, "short"), Load.closed(2, "standard"), Load.closed(1, "agent"),
                                    Load.closed(1, "large")),
                            3, 7, 1, 0, false),
                    new Case("smoke-competition", 16, competition(8, "standard"), 3, 6, 1, 0, false));
        var result = new ArrayList<Case>();
        for (String name : List.of("short", "high", "large"))
            result.add(new Case("direct-" + name, 8, List.of(Load.closed(name.equals("short") ? 80 : 24, name)), 5,
                    20, 1, 0, false));
        for (String name : List.of("default-ingress", "capacity-ingress"))
            result.add(new Case(name, 16, List.of(new Load("normal", A, "short", 0, 48, "normal", 0, false)), 30,
                    60, 1, 0, false));
        for (int n : List.of(8, 16, 32, 64)) {
            for (String name : List.of("short", "standard"))
                result.add(new Case(name + "-" + n, n, Load.closed(n, name)));
            if (n != 16)
                for (int pct : List.of(50, 85, 120))
                    result.add(new Case("arrival-" + n + "-" + pct, n, List.of(), 30, 60, 3, pct, false));
        }

        for (int kb : List.of(4, 32, 128, 240))
            result.add(new Case("context-" + kb, 32,
                    Load.closed(24,
                            kb == 32            ? "standard"
                                    : kb == 240 ? "large"
                                                : "context" + kb)));
        for (String speed : List.of("low", "medium", "high"))
            result.add(new Case("streaming-" + speed + "-frequency", 32, Load.closed(24, speed)));
        for (int seconds : List.of(2, 10, 30))
            for (int hz : List.of(1, 20)) {
                String key = "hold" + seconds + "-" + hz;
                result.add(new Case(
                        "hold-" + seconds + "-" + hz, 32, List.of(Load.closed(24, key)), 30, 120, 3, 0, false));
            }
        for (int n : List.of(0, 8, 14))
            result.add(new Case("shared-" + n, 16, competition(n, "long"), 30, 120, 3, 0, false));
        for (String mode : List.of("reference", "slow", "stall", "cancel", "overload", "recovered")) {
            var loads = new ArrayList<>(List.of(Load.closed(12, "standard")));
            if (mode.equals("overload"))
                loads.add(new Load("disturbance", A, "standard", 24, 0, "normal", 32, false));
            if (Set.of("slow", "stall", "cancel").contains(mode))
                for (int offset : List.of(32, 50, 68))
                    loads.add(new Load("disturbance", A, "pressure", 4, 0, mode, offset, true));
            result.add(new Case(mode, 16, loads, 30, 60, 3, 0, loads.size() > 1));
        }

        result.add(new Case("soak", 32, List.of(Load.closed(24, "mix")), 30, 1800, 1, 0, true));
        return result;
    }

    static List<Case> selection(boolean smoke, String one, String suffix) {
        var all = baseline(smoke);
        if (one == null && suffix == null)
            return all;
        var test = all.stream().filter(x -> x.name.equals(one == null ? suffix : one)).findFirst().orElseThrow();
        if (suffix != null)
            return all.subList(all.indexOf(test), all.size());
        return test.percent == 0
                ? List.of(test)
                : List.of(all.stream().filter(c -> c.name.equals("short-" + test.seats)).findFirst().orElseThrow(),
                        test);
    }

    static List<Integer> rotate(List<Integer> rates, int rotation) {
        var sorted = new ArrayList<>(rates);
        Collections.rotate(sorted, -rotation);
        return sorted;
    }

    static final List<Integer> RATES = List.of(100, 250, 500, 1000), CONFIRM = List.of(500, 1000, 1500, 2000);
    static JsonObject setting(String point) {
        if (point.startsWith("A")) {
            int sessions = List.of(64, 64, 128, 256, 512).get(Integer.parseInt(point.substring(1)));
            return obj("sessions", sessions, "tomcat", point.equals("A0") ? 200 : 640, "workers", 64, "hosts", 2,
                    "candidates", 32, "batch", 100);
        }

        if (point.equals("C1") || point.equals("C3")) {
            var settings = setting(point.equals("C1") ? "B5" : "B10");
            settings.addProperty("batch", 1000);
            return settings;
        }

        int index = Integer.parseInt(point.substring(1)) - 1;
        int[][] pairs = {{64, 64}, {128, 64}, {128, 128}, {256, 128}, {256, 256}, {256, 256}, {512, 256},
                {512, 512}, {1024, 512}, {1024, 1000}};
        return obj("sessions", 512, "tomcat", 640, "workers", pairs[index][0], "hosts", index < 5 ? 2 : 8,
                "candidates", pairs[index][1], "batch", 100);
    }

    static Map<String, List<Integer>> scan(String phase) {
        var result = new LinkedHashMap<String, List<Integer>>();
        if (!phase.equals("supply"))
            for (int i = 0; i < 5; i++)
                result.put("A" + i, List.of(500, 1000));
        if (!phase.equals("admission")) {
            result.put("A4", result.isEmpty() ? List.of(1000, 2000) : List.of(500, 1000, 2000));
            for (int i = 1; i <= 10; i++)
                result.put("B" + i, List.of(1000, 2000));
            for (String key : List.of("C1", "C3"))
                result.put(key, List.of(1000, 2000));
        }

        return result;
    }

    static boolean valid(JsonObject row) {
        return Set.of("achieved", "below_target", "saturated").contains(str(row, "status"));
    }

    static String best(List<JsonObject> records, int rate, Predicate<String> filter) {
        var rows = records.stream().filter(r -> num(r, "target") == rate && filter.test(str(r, "point"))).toList();
        double threshold = .95
                * rows.stream().mapToDouble(r -> d(r.getAsJsonObject("metrics"), "verifiedQps")).max().orElse(0);
        Comparator<JsonObject> tie =
                Comparator.comparingInt((JsonObject r) -> num(r.getAsJsonObject("settings"), "workers"))
                        .thenComparingInt(r -> num(r.getAsJsonObject("settings"), "sessions"))
                        .thenComparingDouble(r -> {
                            var cost = r.getAsJsonObject("costs").get("cpuMillisPerSuccess");
                            return cost == null || cost.isJsonNull() ? Double.POSITIVE_INFINITY
                                                                     : cost.getAsDouble();
                        })
                        .thenComparing(r -> str(r, "point"));
        return rows.stream()
                .filter(r -> d(r.getAsJsonObject("metrics"), "verifiedQps") >= threshold)
                .min(tie)
                .map(r -> str(r, "point"))
                .orElse(null);
    }

    static List<String> choose(List<JsonObject> rows) {
        var valid = rows.stream().filter(ManualPlan::valid).filter(r -> str(r, "phase").equals("scan")).toList();
        var picks = new LinkedHashSet<String>();
        if (valid.stream().anyMatch(r -> str(r, "point").equals("A0")))
            picks.add("A0");
        picks.add(best(valid, 1000, p -> p.startsWith("A")));
        picks.add(best(valid, 1000, p -> !p.startsWith("C")));
        picks.add(best(valid, 2000, p -> true));
        if (valid.stream().anyMatch(r -> str(r, "point").equals("B10")))
            picks.add("B10");
        picks.remove(null);
        return List.copyOf(picks);
    }
}
