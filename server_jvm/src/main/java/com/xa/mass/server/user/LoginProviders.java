package com.xa.mass.server.user;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Only the two built-in, server-chosen providers are supported. */
@Component
final class LoginProviders {
    private static final String ROOT = "xa.mass.authentication.";
    private final Map<String, Client> clients = new LinkedHashMap<>();
    final String origin;

    record Client(String id, String secret, String redirect) {
        @Override public String toString() { return "Login client"; }
    }

    LoginProviders(Environment env) throws IOException {
        origin = env.getProperty(ROOT + "public-origin", "");
        for (String name : List.of("github", "google")) {
            String prefix = ROOT + name + ".";
            if (!env.getProperty(prefix + "enabled", Boolean.class, false)) continue;
            URI base = URI.create(origin);
            if (!"https".equals(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
                    || !origin.equals("https://" + base.getRawAuthority())
                    || !origin.equals(env.getProperty("xa.mass.ingress.portal-origin")))
                throw new IllegalArgumentException("External login requires the configured HTTPS portal origin");
            String id = env.getRequiredProperty(prefix + "client-id");
            Path file = Path.of(env.getRequiredProperty(prefix + "client-secret-file"));
            if (!file.isAbsolute() || !Files.isRegularFile(file) || Files.size(file) > 4096)
                throw new IllegalArgumentException("Invalid login secret file");
            String secret = Files.readString(file).strip();
            if (id.isBlank() || secret.isBlank() || secret.lines().count() != 1)
                throw new IllegalArgumentException("Invalid login client settings");
            clients.put(name, new Client(id, secret, origin + "/api/v1/auth/" + name + "/callback"));
        }
    }

    Set<String> names() { return Set.copyOf(clients.keySet()); }
    Client get(String name) { return clients.get(name); }
}
