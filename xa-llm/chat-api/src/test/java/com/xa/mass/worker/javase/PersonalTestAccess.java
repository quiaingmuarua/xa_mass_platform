package com.xa.mass.worker.javase;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.shortsse.ChatResources;
import java.nio.file.Path;
import java.util.*;
import static org.mockito.Mockito.*;

/** PostgreSQL-backed authorization for the controller contracts. */
public final class PersonalTestAccess implements AutoCloseable {
    public final Consumption consumption;
    private final SupplyDefinitions directory;
    private final String id;
    private final LlmTestDatabase pg;

    public PersonalTestAccess(Path path, ChatResources resources, String owner, String... models) {
        var users = mock(UserDirectory.class);
        pg = new LlmTestDatabase(path,owner);
        directory = pg.definitions();
        directory.change(SupplyDefinitions.Kind.MAKER, Map.of("operation", "create", "revision", 0L,
                "id", "maker", "displayName", "Maker"));
        var mapping = new HashMap<String, String>();
        for (String model : models) {
            var declaration = resources.models().stream().filter(m -> m.modelId().equals(model)).findFirst().orElseThrow();
            directory.change(SupplyDefinitions.Kind.MODEL, Map.of("operation", "create",
                    "revision", directory.read().revision(), "id", model, "modelProvider", "maker", "codingOnly", declaration.codingOnly(), "aliases", declaration.aliases()));
            mapping.put(model, model);
        }
        directory.change(SupplyDefinitions.Kind.CHANNEL, Map.of("operation", "create",
                "revision", directory.read().revision(), "id", "fixture", "displayName", "Fixture",
                "addressMode", "host", "authentication", "none", "modelMapping", mapping));
        consumption = pg.consumption(directory,users);
        id = assign(consumption, users, owner, "fixture", List.of(models));
    }

    public void authenticate(jakarta.servlet.http.HttpServletRequest request) {
        request.setAttribute(AccessKeyFilter.APPLICATION_KEY, id);
    }

    public static String assign(Consumption c, UserDirectory users, String owner, String channel, List<String> models) {
        when(users.findUser(owner)).thenReturn(new UserDirectory.UserView(owner,owner,"member",
                List.of("chat"),false,List.of(),false,false,true,List.of("github"),List.of("chat.use")));
        when(users.allowed(owner,"chat.use","chat")).thenReturn(true);
        save(c, Map.of("group", Map.of("id", "lab", "name", "Lab", "description", "", "enabled", true,
                "revision", 0L, "recommended", false, "defaults", Map.of(), "channels",
                Map.of(channel, Map.of("scope", "selected", "models", models)))));
        save(c, Map.of("userId", owner, "groupId", "lab"));
        return c.issue(owner, null, Map.of("name", "Lab","authorization",c.access(owner).authorization(),
                "assignments",Map.of("maker",channel))).key().keyId();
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
        pg.close();
    }
}
