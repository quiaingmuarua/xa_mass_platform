package com.xa.mass.shortsse;

import java.util.Set;

/** No wildcard. A pilot grant never substitutes for an enabled Key and its normal channel grants. */
public record VideoPilot(Set<String> users, int maxPending, int maxRequestBytes) {
    public static final VideoPilot OFF = new VideoPilot(Set.of(), 32, 4 * 1024 * 1024);
    public VideoPilot {
        users = users == null ? Set.of() : Set.copyOf(users);
        if (users.stream().anyMatch(user -> user.isBlank() || user.contains("*") || !user.equals(user.strip()))
                || maxPending < 1 || maxPending > 4096 || maxRequestBytes < 1 || maxRequestBytes > 8 * 1024 * 1024)
            throw new IllegalArgumentException("Invalid XA LLM video pilot users, capacity (1..4096) or input (1..8388608)");
    }

    boolean enabled() { return !users.isEmpty(); }
}
