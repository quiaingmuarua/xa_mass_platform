package com.xa.mass.server.user;

import com.xa.mass.server.task.directory.TaskUserId;
import com.xa.mass.server.user.UserDirectory.EnrollmentPolicy;
import com.xa.mass.server.user.UserDirectory.Role;
import com.xa.mass.server.user.UserDirectory.User;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Resolves ordinary business access while building a directory snapshot, never on the request path. */
final class MemberAccess {
    static final String ID = "member";
    static final Set<String> EXTRA = Set.of("runtime.view", "batch-checks.configuration", "batch-checks.diagnostics");
    static final Set<String> BASE = Set.of("platform.use", "console.view", "credits.view",
            "messages.use", "batch-checks.tasks");
    private final Role template;
    private final String application;
    private final String use;
    private final String home;
    private final Map<String, List<String>> extra;
    // Users with different raw Project IDs still share the same immutable permission list.
    private record Scope(boolean platform, boolean application, boolean messages, boolean checks, List<String> extra) {}
    private final Map<Scope, Role> variants = new HashMap<>();

    MemberAccess(Role template, @Nullable EnrollmentPolicy enrollment, Map<String, List<String>> extra) {
        this.template = template;
        this.extra = extra;
        application = enrollment == null ? "chat" : enrollment.project();
        use = enrollment == null ? "chat.use" : enrollment.use();
        home = enrollment == null ? "/llm/" : enrollment.home();
        validateTemplate(template, enrollment);
    }

    static void validateTemplate(Role template, @Nullable EnrollmentPolicy enrollment) {
        String use = enrollment == null ? "chat.use" : enrollment.use();
        var permissions = template.permissions();
        if (!template.taskScope().equals("own") || !template.projectScope().equals("assigned")
                || !permissions.contains("platform.use") || permissions.stream().distinct().count() != permissions.size()
                || permissions.stream().anyMatch(p -> !BASE.contains(p) && !p.equals(use)))
            throw new IllegalArgumentException("Invalid ordinary member preset");
        if (enrollment != null && enrollment.enabled() && !permissions.contains(use))
            throw new IllegalArgumentException("Member creation requires " + use + " in the member preset");
    }

    static Map<String, List<String>> checkedGrants(Map<String, List<String>> grants) {
        if (grants == null) throw new IllegalArgumentException("Missing member grants");
        if (grants.isEmpty()) return Map.of();
        var result = new HashMap<String, List<String>>();
        grants.forEach((id, permissions) -> {
            if (!TaskUserId.normalize(id).equals(id) || permissions == null || permissions.isEmpty()
                    || !EXTRA.containsAll(permissions) || Set.copyOf(permissions).size() != permissions.size())
                throw new IllegalArgumentException("Invalid member permission grant");
            result.put(id, List.copyOf(permissions));
        });
        return Map.copyOf(result);
    }

    static boolean eligibleExtra(String permission, boolean checks) {
        return checks || permission.equals("runtime.view");
    }

    Role forUser(User user) {
        var ids = user.projectIds();
        boolean app = ids.contains(application);
        boolean platform = ids.size() > (app ? 1 : 0);
        return variants.computeIfAbsent(new Scope(platform, app, ids.contains("messages"), ids.contains("batch-checks"),
                platform ? extra.getOrDefault(user.userId(), List.of()) : List.of()), this::project);
    }

    private Role project(Scope scope) {
        var permissions = new ArrayList<String>();
        for (var permission : template.permissions()) {
            boolean allowed = switch (permission) {
                case "platform.use", "console.view", "credits.view" -> scope.platform;
                case "messages.use" -> scope.messages;
                case "batch-checks.tasks" -> scope.checks;
                default -> permission.equals(use) && scope.application;
            };
            if (allowed) permissions.add(permission);
        }
        for (var permission : scope.extra)
            if (eligibleExtra(permission, scope.checks)) permissions.add(permission);
        String entry = "/?view=home";
        if (permissions.contains("console.view")) {
            if (permissions.contains("batch-checks.tasks")) entry = "/batch-checks";
            else if (permissions.contains("messages.use")) entry = "/messages";
            else if (permissions.contains("runtime.view")) entry = "/runtime/workers";
        } else if (permissions.contains(use)) entry = home;
        return new Role(ID, template.label(), List.copyOf(permissions), "own", "assigned", entry);
    }
}
