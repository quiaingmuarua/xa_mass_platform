package com.xa.mass.server.assembly.runtime;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/** Host startup input for decoupled write-side Tracepoint -> Platform Properties projections. */
public record FeedbackProjectionsProperties(Map<String, Group> groups) {
    public FeedbackProjectionsProperties {
        var values = new TreeMap<String, Group>();
        if (groups != null) {
            groups.forEach((key, value) -> {
                requireName(key, "groups");
                if (value == null) throw invalid("groups." + key + " must be an object");
                values.put(key, value);
            });
        }
        groups = Collections.unmodifiableMap(values);
    }

    public record AssignmentWindow(
            String timestampProperty,
            String countProperty,
            long windowMillis,
            long maxCount,
            List<String> messageEvents
    ) {
        public AssignmentWindow {
            requireName(timestampProperty, "assignment-window.timestamp-property");
            requireName(countProperty, "assignment-window.count-property");
            if (timestampProperty.equals(countProperty)) {
                throw invalid("assignment-window property fields must differ");
            }
            positive(windowMillis, "assignment-window.window-millis");
            positive(maxCount, "assignment-window.max-count");
            messageEvents = normalizeEvents(messageEvents, "assignment-window.message-events");
        }
    }

    public record FailureCooldown(
            String streakProperty,
            String cooldownUntilProperty,
            int failureThreshold,
            long cooldownMillis,
            List<String> messageEvents
    ) {
        public FailureCooldown {
            requireName(streakProperty, "failure-cooldown.streak-property");
            requireName(cooldownUntilProperty, "failure-cooldown.cooldown-until-property");
            if (streakProperty.equals(cooldownUntilProperty)) {
                throw invalid("failure-cooldown property fields must differ");
            }
            positive(failureThreshold, "failure-cooldown.failure-threshold");
            positive(cooldownMillis, "failure-cooldown.cooldown-millis");
            messageEvents = normalizeEvents(messageEvents, "failure-cooldown.message-events");
        }
    }

    public record Group(
            @Nullable List<AssignmentWindow> assignmentWindows,
            @Nullable List<FailureCooldown> failureCooldowns
    ) {
        public Group {
            assignmentWindows = assignmentWindows == null ? List.of() : List.copyOf(assignmentWindows);
            failureCooldowns = failureCooldowns == null ? List.of() : List.copyOf(failureCooldowns);
        }
    }

    private static List<String> normalizeEvents(@Nullable List<String> input, String field) {
        if (input == null || input.isEmpty()) {
            throw invalid(field + " must not be empty");
        }
        input.forEach(value -> requireName(value, field));
        if (new HashSet<>(input).size() != input.size()) {
            throw invalid(field + " contains duplicate names");
        }
        return input.stream().sorted().toList();
    }

    private static void requireName(@Nullable String value, String field) {
        if (value == null || value.isBlank()) throw invalid(field + " must be nonblank");
    }

    private static void positive(long value, String field) {
        if (value <= 0) throw invalid(field + " must be positive");
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(
                "operation=workerBindings.assemble xa.mass.worker-assembly.feedback-projections." + message
        );
    }
}
