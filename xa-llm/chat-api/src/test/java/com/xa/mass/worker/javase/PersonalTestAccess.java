package com.xa.mass.worker.javase;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import java.nio.file.Path;
import java.util.*;
import static org.mockito.Mockito.*;

/** Real, temp-file authorization for the controller contracts. */
public final class PersonalTestAccess implements AutoCloseable {
    public final Consumption consumption;
    private final SupplyDefinitions directory;
    private final String id;

    public PersonalTestAccess(Path path, ChatResources resources, String owner, String... models) {
        var users = mock(UserDirectory.class);
        directory = new SupplyDefinitions(resources, path.resolve("definitions"), true);
        directory.change(SupplyDefinitions.Kind.MAKER, Map.of("operation", "create", "revision", 0L,
                "id", "maker", "displayName", "Maker"));
        var mapping = new HashMap<String, String>();
        for (String model : models) {
            directory.change(SupplyDefinitions.Kind.MODEL, Map.of("operation", "create",
                    "revision", directory.read().revision(), "id", model, "modelProvider", "maker"));
            mapping.put(model, model);
        }
        directory.change(SupplyDefinitions.Kind.CHANNEL, Map.of("operation", "create",
                "revision", directory.read().revision(), "id", "fixture", "displayName", "Fixture",
                "addressMode", "host", "authentication", "none", "modelMapping", mapping));
        consumption = new Consumption(path.resolve("keys"), directory, resources, () -> users);
        id = assign(consumption, users, owner, "fixture", List.of(models));
    }

    public void authenticate(jakarta.servlet.http.HttpServletRequest request) {
        request.setAttribute(AccessKeyFilter.APPLICATION_KEY, id);
    }

    static String assign(Consumption c, UserDirectory users, String owner, String channel, List<String> models) {
        when(users.containsUser(owner)).thenReturn(true);
        save(c, Map.of("group", Map.of("id", "lab", "name", "Lab", "description", "", "enabled", true,
                "revision", 0L, "recommended", false, "routes",
                Map.of("maker", Map.of("channel", channel, "models", models)))));
        save(c, Map.of("userId", owner, "groupId", "lab"));
        return c.issue(owner, null, Map.of("name", "Lab")).key().keyId();
    }

    private static void save(Consumption c, Map<String, Object> draft) {
        var body = new HashMap<>(draft);
        body.put("revision", c.policy().revision());
        body.put("definitionRevision", c.policy().definitionRevision());
        body.put("confirmation", c.change(body, false).confirmation());
        c.change(body, true);
    }

    @Override public void close() {
        consumption.close();
        directory.close();
    }
}
