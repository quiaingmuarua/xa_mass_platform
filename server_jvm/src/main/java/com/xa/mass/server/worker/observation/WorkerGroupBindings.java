package com.xa.mass.server.worker.observation;

import com.xa.mass.server.assembly.runtime.FeedbackProjectionsProperties;
import com.xa.mass.server.assembly.runtime.FixedWindowBindingsProperties;
import com.xa.mass.server.assembly.runtime.TargetPoolBindingsProperties;
import com.xa.mass.workermatching.FixedWindowPoolDefinition;
import com.xa.mass.workermatching.FixedWindowPoolDefinition.WindowLimit;
import com.xa.mass.workermatching.MatchingGroup;
import com.xa.mass.workermatching.TargetPoolDefinition;
import com.xa.mass.workermatching.buckets.TupleBuckets;
import java.util.*;
import org.jspecify.annotations.Nullable;

/** One immutable host Group expansion. Project admission does not enable resources. */
public final class WorkerGroupBindings {
    public record Feedback(String observationEventName, List<String> messageEvents) {
        public Feedback { messageEvents = List.copyOf(messageEvents); }
    }
    public record WindowPool(String poolName, String functionName, String timestampProperty,
                             String countProperty, long windowMillis, long maxCount, Feedback feedback) {}
    public record TargetPoolDimension(String name, String source, String propertyKey, boolean required, boolean multiValue) {}
    public record TargetPoolWindow(String timestampProperty, String countProperty, long windowMillis, long maxCount) {}
    public record TargetPoolView(
            String poolName,
            String functionName,
            List<TargetPoolDimension> dimensions,
            @Nullable TargetPoolWindow fixedWindow,
            @Nullable String cooldownUntilProperty
    ) {
        public TargetPoolView { dimensions = List.copyOf(dimensions); }
    }
    public record FeedbackProjectionView(
            String kind,
            List<String> observationEvents,
            List<String> messageEvents,
            List<String> targetProperties,
            Map<String, Long> parameters
    ) {
        public FeedbackProjectionView {
            observationEvents = List.copyOf(observationEvents);
            messageEvents = List.copyOf(messageEvents);
            targetProperties = List.copyOf(targetProperties);
            parameters = Map.copyOf(parameters);
        }
    }
    public record Group(
            List<WindowPool> fixedWindowPools,
            List<TargetPoolView> targetPools,
            List<FeedbackProjectionView> feedbackProjections
    ) {
        public Group(List<WindowPool> fixedWindowPools) {
            this(fixedWindowPools, List.of(), List.of());
        }
        public Group {
            fixedWindowPools = List.copyOf(fixedWindowPools);
            targetPools = List.copyOf(targetPools);
            feedbackProjections = List.copyOf(feedbackProjections);
        }
    }

    private final Map<String, MatchingGroup> matchingGroups;
    private final List<FixedWindowPoolDefinition> definitions;
    private final List<TargetPoolDefinition> targetPoolDefinitions;
    private final List<WorkerPropertyProjection> projections;
    private final Map<String, Group> groups;
    private final Map<String, Set<String>> requiredEvents;

    public WorkerGroupBindings(Map<String, MatchingGroup> original, FixedWindowBindingsProperties config,
                               List<FixedWindowPoolDefinition> externalDefinitions) {
        this(original, config, externalDefinitions,
                new TargetPoolBindingsProperties(null, null),
                new FeedbackProjectionsProperties(null),
                List.of());
    }

    public WorkerGroupBindings(Map<String, MatchingGroup> original, FixedWindowBindingsProperties config,
                               List<FixedWindowPoolDefinition> externalDefinitions,
                               TargetPoolBindingsProperties targetConfig,
                               FeedbackProjectionsProperties feedbackConfig,
                               List<TargetPoolDefinition> externalTargetPools) {
        var enabled = new TreeMap<>(original);
        var limits = new TreeMap<String, Map<String, WindowLimit>>();
        var functionNames = new HashSet<String>();
        config.pools().forEach((name, pool) -> {
            if (!functionNames.add(pool.functionName())) throw invalid("fixed-window.pools." + name, "duplicate function " + pool.functionName());
            limits.put(name, new TreeMap<>());
        });
        original.forEach((group, value) -> {
            var pools = new TreeSet<>(value.pools()); pools.retainAll(config.pools().keySet());
            var functions = new TreeSet<>(value.functions()); functions.retainAll(functionNames);
            if (!pools.isEmpty() || !functions.isEmpty())
                throw invalid("fixed-window.groups." + group, "duplicate raw Matching enablement: Pools " + pools + ", functions " + functions);
        });

        var windowViewsByGroup = new TreeMap<String, List<WindowPool>>();
        var targetViewsByGroup = new TreeMap<String, List<TargetPoolView>>();
        var feedbackViewsByGroup = new TreeMap<String, List<FeedbackProjectionView>>();
        var writeFieldsByGroup = new TreeMap<String, Set<String>>();
        var required = new TreeMap<String, Set<String>>();

        var assignedSelections = new LinkedHashMap<String, List<WorkerPropertyProjection.Projection>>();
        var failedSelections = new LinkedHashMap<String, List<WorkerPropertyProjection.Projection>>();
        var succeededSelections = new LinkedHashMap<String, List<WorkerPropertyProjection.Projection>>();

        // 1. Existing paired fixed-window bindings (100% backward compatible)
        config.groups().forEach((group, binding) -> {
            String path = "fixed-window.groups." + group;
            var previous = enabled.getOrDefault(group, new MatchingGroup(Set.of(), Set.of()));
            var pools = new TreeSet<>(previous.pools()); var functions = new TreeSet<>(previous.functions());
            var poolViews = new ArrayList<WindowPool>();
            var groupAssigned = assignedSelections.computeIfAbsent(group, ignored -> new ArrayList<>());
            var events = new TreeSet<String>();
            var fields = writeFieldsByGroup.computeIfAbsent(group, ignored -> new HashSet<>());
            var feedbackViews = feedbackViewsByGroup.computeIfAbsent(group, ignored -> new ArrayList<>());
            binding.pools().forEach((name, overrides) -> {
                var pool = config.pools().get(name);
                if (pool == null) throw invalid(path + ".pools." + name, "unknown Pool " + name);
                var limit = new WindowLimit(overrides.windowMillis() == null ? pool.windowMillis() : overrides.windowMillis(),
                        overrides.maxCount() == null ? pool.maxCount() : overrides.maxCount());
                if (!fields.add(pool.timestampProperty()) || !fields.add(pool.countProperty()))
                    throw invalid(path + ".pools." + name, "overlapping feedback Platform Properties fields");
                var projection = new AssignmentWindowProjection(limit.windowMillis(), pool.timestampProperty(), pool.countProperty());
                for (String event : pool.feedback().messageEvents()) {
                    if (!events.add(event)) throw invalid(path + ".pools." + name, "duplicate worker.assigned selection: " + event);
                    groupAssigned.add(new WorkerPropertyProjection.Projection(event, projection::project));
                }
                limits.get(name).put(group, limit);
                pools.add(name); functions.add(pool.functionName());
                poolViews.add(new WindowPool(name, pool.functionName(), pool.timestampProperty(), pool.countProperty(),
                        limit.windowMillis(), limit.maxCount(), new Feedback("worker.assigned", pool.feedback().messageEvents())));
                feedbackViews.add(new FeedbackProjectionView(
                        "assignment_window",
                        List.of("worker.assigned"),
                        pool.feedback().messageEvents(),
                        List.of(pool.timestampProperty(), pool.countProperty()),
                        Map.of("windowMillis", limit.windowMillis(), "maxCount", limit.maxCount())
                ));
            });
            enabled.put(group, new MatchingGroup(pools, functions));
            required.computeIfAbsent(group, ignored -> new TreeSet<>()).addAll(events);
            windowViewsByGroup.put(group, poolViews);
        });

        // 2. Decoupled read-side TargetPools
        var targetWindowLimits = new TreeMap<String, Map<String, WindowLimit>>();
        var targetFunctionNames = new HashSet<String>();
        targetConfig.pools().forEach((name, pool) -> {
            if (config.pools().containsKey(name)) {
                throw invalid("target-pools.pools." + name, "collides with fixed-window Pool " + name);
            }
            if (!targetFunctionNames.add(pool.functionName()) || functionNames.contains(pool.functionName())) {
                throw invalid("target-pools.pools." + name, "duplicate function " + pool.functionName());
            }
            if (pool.fixedWindow() != null) {
                targetWindowLimits.put(name, new TreeMap<>());
            }
        });
        original.forEach((group, value) -> {
            var pools = new TreeSet<>(value.pools()); pools.retainAll(targetConfig.pools().keySet());
            var functions = new TreeSet<>(value.functions()); functions.retainAll(targetFunctionNames);
            if (!pools.isEmpty() || !functions.isEmpty())
                throw invalid("target-pools.groups." + group, "duplicate raw Matching enablement: Pools " + pools + ", functions " + functions);
        });
        targetConfig.groups().forEach((group, binding) -> {
            String path = "target-pools.groups." + group;
            var previous = enabled.getOrDefault(group, new MatchingGroup(Set.of(), Set.of()));
            var pools = new TreeSet<>(previous.pools()); var functions = new TreeSet<>(previous.functions());
            var views = targetViewsByGroup.computeIfAbsent(group, ignored -> new ArrayList<>());
            binding.pools().forEach((name, overrides) -> {
                var pool = targetConfig.pools().get(name);
                if (pool == null) throw invalid(path + ".pools." + name, "unknown TargetPool " + name);
                TargetPoolWindow windowView = null;
                if (pool.fixedWindow() != null) {
                    var fw = pool.fixedWindow();
                    var limit = new WindowLimit(
                            overrides.windowMillis() == null ? fw.windowMillis() : overrides.windowMillis(),
                            overrides.maxCount() == null ? fw.maxCount() : overrides.maxCount());
                    targetWindowLimits.get(name).put(group, limit);
                    windowView = new TargetPoolWindow(fw.timestampProperty(), fw.countProperty(), limit.windowMillis(), limit.maxCount());
                } else if (overrides.windowMillis() != null || overrides.maxCount() != null) {
                    throw invalid(path + ".pools." + name, "window overrides require fixed-window declaration on TargetPool");
                }
                pools.add(name); functions.add(pool.functionName());
                var dimViews = pool.dimensions().stream()
                        .map(d -> new TargetPoolDimension(d.name(), d.source(), d.propertyKey(), Boolean.TRUE.equals(d.required()), Boolean.TRUE.equals(d.multiValue())))
                        .toList();
                views.add(new TargetPoolView(name, pool.functionName(), dimViews, windowView, pool.cooldownUntilProperty()));
            });
            enabled.put(group, new MatchingGroup(pools, functions));
        });

        // 3. Decoupled write-side Tracepoint Feedback Projections (multiple projections per messageEvent allowed!)
        feedbackConfig.groups().forEach((group, groupFeedback) -> {
            String path = "feedback-projections.groups." + group;
            var fields = writeFieldsByGroup.computeIfAbsent(group, ignored -> new HashSet<>());
            var feedbackViews = feedbackViewsByGroup.computeIfAbsent(group, ignored -> new ArrayList<>());
            var groupAssigned = assignedSelections.computeIfAbsent(group, ignored -> new ArrayList<>());
            var groupFailed = failedSelections.computeIfAbsent(group, ignored -> new ArrayList<>());
            var groupSucceeded = succeededSelections.computeIfAbsent(group, ignored -> new ArrayList<>());
            var groupRequired = required.computeIfAbsent(group, ignored -> new TreeSet<>());

            for (var aw : groupFeedback.assignmentWindows()) {
                if (!fields.add(aw.timestampProperty()) || !fields.add(aw.countProperty())) {
                    throw invalid(path + ".assignment-windows", "overlapping feedback Platform Properties fields");
                }
                var projection = new AssignmentWindowProjection(aw.windowMillis(), aw.timestampProperty(), aw.countProperty());
                for (String event : aw.messageEvents()) {
                    groupAssigned.add(new WorkerPropertyProjection.Projection(event, projection::project));
                    if (!"*".equals(event)) groupRequired.add(event);
                }
                feedbackViews.add(new FeedbackProjectionView(
                        "assignment_window",
                        List.of("worker.assigned"),
                        aw.messageEvents(),
                        List.of(aw.timestampProperty(), aw.countProperty()),
                        Map.of("windowMillis", aw.windowMillis())
                ));
            }

            for (var fc : groupFeedback.failureCooldowns()) {
                if (!fields.add(fc.streakProperty()) || !fields.add(fc.cooldownUntilProperty())) {
                    throw invalid(path + ".failure-cooldowns", "overlapping feedback Platform Properties fields");
                }
                var projection = new FailureCooldownProjection(
                        fc.failureThreshold(), fc.cooldownMillis(), fc.streakProperty(), fc.cooldownUntilProperty());
                for (String event : fc.messageEvents()) {
                    groupFailed.add(new WorkerPropertyProjection.Projection(event, projection::projectFailure));
                    groupSucceeded.add(new WorkerPropertyProjection.Projection(event, projection::projectSuccess));
                    if (!"*".equals(event)) groupRequired.add(event);
                }
                feedbackViews.add(new FeedbackProjectionView(
                        "failure_cooldown",
                        List.of("worker.execution.failed", "worker.execution.succeeded"),
                        fc.messageEvents(),
                        List.of(fc.streakProperty(), fc.cooldownUntilProperty()),
                        Map.of("failureThreshold", (long) fc.failureThreshold(), "cooldownMillis", fc.cooldownMillis())
                ));
            }
        });

        // 4. Cross-check read-side TargetPool fixed-window consistency against write-side assignment-window projections
        targetViewsByGroup.forEach((group, pools) -> {
            var groupFeedback = feedbackViewsByGroup.getOrDefault(group, List.of());
            for (var poolView : pools) {
                var fw = poolView.fixedWindow();
                if (fw == null) continue;
                for (var proj : groupFeedback) {
                    if (!"assignment_window".equals(proj.kind())) continue;
                    var props = proj.targetProperties();
                    boolean sameTimestamp = props.contains(fw.timestampProperty());
                    boolean sameCount = props.contains(fw.countProperty());
                    if (sameTimestamp != sameCount) {
                        throw invalid("target-pools.groups." + group + ".pools." + poolView.poolName(),
                                "partially overlaps assignment-window feedback properties " + props);
                    }
                    if (sameTimestamp) {
                        long writeWindowMillis = proj.parameters().getOrDefault("windowMillis", -1L);
                        if (writeWindowMillis != fw.windowMillis()) {
                            throw invalid("target-pools.groups." + group + ".pools." + poolView.poolName(),
                                    "fixed-window windowMillis (" + fw.windowMillis()
                                            + ") disagrees with feedback assignment-window windowMillis ("
                                            + writeWindowMillis + ")");
                        }
                    }
                }
            }
        });

        var definitions = new ArrayList<>(externalDefinitions);
        config.pools().forEach((name, pool) -> definitions.add(new FixedWindowPoolDefinition(name, pool.functionName(),
                pool.timestampProperty(), pool.countProperty(), limits.get(name))));

        var targetDefinitions = new ArrayList<>(externalTargetPools);
        targetConfig.pools().forEach((name, pool) -> {
            var dims = pool.dimensions().stream()
                    .map(d -> new TupleBuckets.Dimension(
                            d.name(),
                            "platform".equals(d.source()) ? TupleBuckets.Source.PLATFORM : TupleBuckets.Source.WORKER,
                            d.propertyKey(),
                            Boolean.TRUE.equals(d.required()), Boolean.TRUE.equals(d.multiValue())))
                    .toList();
            TargetPoolDefinition.FixedWindowSpec fwSpec = pool.fixedWindow() == null ? null :
                    new TargetPoolDefinition.FixedWindowSpec(
                            pool.fixedWindow().timestampProperty(),
                            pool.fixedWindow().countProperty(),
                            targetWindowLimits.get(name));
            targetDefinitions.add(new TargetPoolDefinition(name, pool.functionName(), dims, fwSpec, pool.cooldownUntilProperty()));
        });

        var allProjections = new ArrayList<WorkerPropertyProjection>();
        if (hasAny(assignedSelections)) allProjections.add(toProjection("worker.assigned", assignedSelections));
        if (hasAny(failedSelections)) allProjections.add(toProjection("worker.execution.failed", failedSelections));
        if (hasAny(succeededSelections)) allProjections.add(toProjection("worker.execution.succeeded", succeededSelections));

        var allGroupIds = new TreeSet<String>();
        allGroupIds.addAll(windowViewsByGroup.keySet());
        allGroupIds.addAll(targetViewsByGroup.keySet());
        allGroupIds.addAll(feedbackViewsByGroup.keySet());
        var views = new TreeMap<String, Group>();
        for (String group : allGroupIds) {
            views.put(group, new Group(
                    windowViewsByGroup.getOrDefault(group, List.of()),
                    targetViewsByGroup.getOrDefault(group, List.of()),
                    feedbackViewsByGroup.getOrDefault(group, List.of())));
        }

        var immutableRequired = new TreeMap<String, Set<String>>();
        required.forEach((group, set) -> {
            if (!set.isEmpty()) immutableRequired.put(group, Collections.unmodifiableSet(set));
        });

        this.matchingGroups = Collections.unmodifiableMap(enabled);
        this.definitions = List.copyOf(definitions);
        this.targetPoolDefinitions = List.copyOf(targetDefinitions);
        this.projections = List.copyOf(allProjections);
        this.groups = Collections.unmodifiableMap(views);
        this.requiredEvents = Collections.unmodifiableMap(immutableRequired);
    }

    private static boolean hasAny(Map<String, List<WorkerPropertyProjection.Projection>> selections) {
        return selections.values().stream().anyMatch(list -> !list.isEmpty());
    }

    private static WorkerPropertyProjection toProjection(
            String observationEvent, Map<String, List<WorkerPropertyProjection.Projection>> selections) {
        var filtered = new LinkedHashMap<String, List<WorkerPropertyProjection.Projection>>();
        selections.forEach((group, list) -> {
            if (!list.isEmpty()) filtered.put(group, List.copyOf(list));
        });
        return new WorkerPropertyProjection(observationEvent, filtered);
    }

    private static IllegalArgumentException invalid(String path, String message) {
        return new IllegalArgumentException("operation=workerBindings.assemble xa.mass.worker-assembly." + path + ": " + message);
    }

    public Map<String, MatchingGroup> matchingGroups() { return matchingGroups; }
    public List<FixedWindowPoolDefinition> definitions() { return definitions; }
    public List<TargetPoolDefinition> targetPoolDefinitions() { return targetPoolDefinitions; }
    public List<WorkerPropertyProjection> projections() { return projections; }
    public Map<String, Set<String>> requiredEvents() { return requiredEvents; }
    public Group group(String group) { return groups.getOrDefault(group, new Group(List.of(), List.of(), List.of())); }
}
