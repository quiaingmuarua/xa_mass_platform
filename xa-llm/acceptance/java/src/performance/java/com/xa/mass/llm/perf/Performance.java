package com.xa.mass.llm.perf;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static com.xa.mass.llm.perf.Data.*;

public final class Performance {
    final Bridge bridge = new Bridge();
    final Map<String, String> options = new LinkedHashMap<>();
    final List<Path> scans = new ArrayList<>();
    final String suite;
    final Path out;
    final boolean shortDiagnostic;
    final String budget;
    JsonObject environment;
    static final Set<String> SUITES = Set.of("preflight", "smoke", "baseline", "challenge", "challenge-smoke",
            "scale", "delivery-short-diagnostic", "delivery", "delivery-smoke", "delivery-smoke-down");

    Performance(String[] args) {
        check(args.length % 2 == 0, "option_value");
        var flags = Set.of("--suite", "--budget", "--case", "--source-dir", "--release-dir", "--history", "--repetitions",
                "--output", "--scale-phase", "--scale-resume", "--start-at", "--diagnostics");
        for (int i = 0; i < args.length; i += 2) {
            if (args[i].equals("--scale-scan"))
                scans.add(Path.of(args[i + 1]));
            else
                check(flags.contains(args[i]) && options.put(args[i], args[i + 1]) == null, "invalid_option");
        }

        String one = options.get("--case");
        check((one != null) != options.containsKey("--suite"), "suite_or_case");
        if (one == null) {
            suite = options.get("--suite");
        } else if (one.matches("stream-(100|250|500|1000)")) {
            suite = "challenge";
        } else {
            check(ManualPlan.baseline(false).stream().anyMatch(c -> c.name().equals(one)), "unknown_case");
            suite = "baseline";
        }

        check(SUITES.contains(suite), "unknown_suite");
        shortDiagnostic = suite.equals("delivery-short-diagnostic");
        check(shortDiagnostic || !options.containsKey("--budget"), "diagnostic_budget_only");
        budget = options.getOrDefault("--budget", str(Workload.SPEC, "budget"));
        check(Workload.CONFIG.getAsJsonObject("deliveryBudgets").has(budget), "unknown_budget");
        boolean source = options.containsKey("--source-dir");
        check(source != options.containsKey("--release-dir"), "artifact_source");
        boolean scale = suite.equals("scale"), delivery = suite.startsWith("delivery");
        check(suite.startsWith("challenge") || source == (delivery || scale), "wrong_assets");
        if (options.containsKey("--repetitions"))
            check(suite.startsWith("challenge") && Set.of("1", "3").contains(options.get("--repetitions")),
                    "repetitions");
        if (options.containsKey("--history"))
            check((delivery && !shortDiagnostic) || suite.startsWith("challenge"), "history");
        if (options.containsKey("--diagnostics"))
            check(Set.of("off", "jfr").contains(options.get("--diagnostics"))
                            && (one != null || options.get("--diagnostics").equals("off")),
                    "diagnostics");
        if (options.containsKey("--start-at"))
            check(suite.equals("baseline") && one == null
                            && Set.of("reference", "soak").contains(options.get("--start-at")),
                    "baseline_suffix");
        String phase = options.getOrDefault("--scale-phase", "full");
        check(Set.of("full", "admission", "supply", "confirmation").contains(phase)
                        && (scale || phase.equals("full") && !options.containsKey("--scale-resume"))
                        && (phase.equals("full") || !options.containsKey("--scale-resume"))
                        && phase.equals("confirmation") == !scans.isEmpty(),
                "scale_options");
        check(options.containsKey("--output"), "output_required");
        out = Path.of(options.get("--output")).toAbsolutePath();
    }

    static String executableHash() throws Exception {
        return digest(Path.of(Performance.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
    }

    void run() throws Exception {
        check(!Files.exists(out), "existing_output");
        Files.createDirectories(out);
        boolean source = options.containsKey("--source-dir");
        int descriptors = suite.equals("scale") || suite.startsWith("delivery") ? 8192 : 0;
        var inputs = bridge.ask("prepare",
                obj("source", source, "directory", options.get(source ? "--source-dir" : "--release-dir"),
                        "output", out.toString(), "minDescriptors", descriptors));
        check(inputs.getAsJsonArray("nofile").get(0).getAsLong() >= descriptors, "insufficient_descriptors");
        var calibration = Resources.calibrate(inputs);
        bridge.ask("calibrated", obj());
        var env = obj("commit", str(inputs, "commit"), "calibration", calibration, "releases",
                inputs.get("inputs"), "image", inputs.get("image"), "java",
                System.getProperty("java.runtime.version"), "engine", Delivery.ENGINE, "cliSha256",
                executableHash(), "sdk", com.anthropic.core.Properties.getPackageVersion(), "kernel",
                System.getProperty("os.version"), "arch", System.getProperty("os.arch"));
        for (String field : List.of("affinity", "nofile", "nproc"))
            env.add(field, inputs.get(field));
        var limits = obj();
        for (String name : List.of("cpu.max", "memory.max", "pids.max")) {
            var path = Path.of("/sys/fs/cgroup", name);
            if (Files.exists(path))
                limits.addProperty(name, Files.readString(path).strip());
        }

        env.add("limits", limits);
        env.addProperty("cpu",
                Files.readAllLines(Path.of("/proc/cpuinfo"))
                        .stream()
                        .filter(s -> s.startsWith("model name"))
                        .findFirst()
                        .orElse(System.getProperty("os.arch")));
        environment = env;
        write(out.resolve("environment.json"), env);
        if (suite.startsWith("delivery")) {
            var cpus = inputs.getAsJsonArray("affinity");
            check(cpus.size() >= 4, "insufficient_cpus");
            var list = new StringJoiner(",");
            var profile = Delivery.budgetConfig(budget);
            int firstHelper = yes(profile, "shared") ? 0 : num(profile, "runtimeCpus");
            for (int i = firstHelper; i < cpus.size(); i++)
                list.add(cpus.get(i).getAsString());
            var taskset = new ProcessBuilder(
                    "taskset", "-apc", list.toString(), Long.toString(ProcessHandle.current().pid()))
                                  .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                  .start();
            check(taskset.waitFor() == 0, "helper_affinity");
            new Delivery(this).run();
        } else if (!suite.equals("preflight"))
            new Manual(this).run();
        bridge.ask("finish", obj());
    }

    public static void main(String[] args) {
        try {
            if (args.length == 0 || args[0].equals("--help")) {
                System.out.println("run_capacity.py (--suite " + SUITES
                        + " | --case NAME) (--source-dir DIR | --release-dir DIR) --output NEW_DIR");
                System.out.println(
                        "Cases: " + ManualPlan.baseline(false).stream().map(ManualPlan.Case::name).toList()
                        + " and stream-{100,250,500,1000}");
                System.out.println("Only delivery-short-diagnostic accepts --budget "
                        + Workload.CONFIG.getAsJsonObject("deliveryBudgets").keySet());
                System.out.println("Offline commands: stage SOURCE PUBLIC | gate PUBLIC | report DIR | plot DIR");
                return;
            }
            switch (args[0]) {
                case "stage" -> Publication.stage(Path.of(args[1]),Path.of(args[2]));
                case "gate" -> Publication.gate(Path.of(args[1]));
                case "report","plot" -> Manual.report(Path.of(args[1]),args[0].equals("plot"));
                default -> new Performance(args).run();
            }
        } catch(Throwable e) {
            // Errors may contain complete payloads or headers. Expose only categories and source lines.
            while(e instanceof java.util.concurrent.ExecutionException && e.getCause()!=null)e=e.getCause();
            System.err.println("Performance failed: "+(e instanceof Failure?e.getMessage():e.getClass().getSimpleName()));
                    Arrays.stream(e.getStackTrace())
                            .filter(s -> s.getClassName().startsWith("com.xa.mass.llm.perf."))
                            .limit(6)
                            .forEach(frame
                                    -> System.err.println(frame.getFileName() + " " + frame.getLineNumber()));
                    System.exit(1);
            }
        }
    }
