package com.xa.mass.client;

import java.util.List;

/** The current user and scopes reported by the configured Runtime. */
public record Identity(String userId, String displayName, String roleId, List<String> permissions,
                       String taskScope, String projectScope, List<String> projectIds, boolean workerProvider,
                       List<String> workerGroupIds) {
    public Identity(String userId, String displayName, String roleId, List<String> permissions,
                    String taskScope, String projectScope, List<String> projectIds, boolean workerProvider) {
        this(userId, displayName, roleId, permissions, taskScope, projectScope, projectIds, workerProvider, List.of());
    }
    public Identity(String userId, String displayName, String roleId, List<String> permissions,
                    String taskScope, String projectScope, List<String> projectIds) {
        this(userId, displayName, roleId, permissions, taskScope, projectScope, projectIds, false);
    }
    public Identity {
        permissions = List.copyOf(permissions);
        projectIds = List.copyOf(projectIds);
        workerGroupIds = List.copyOf(workerGroupIds);
    }
}
