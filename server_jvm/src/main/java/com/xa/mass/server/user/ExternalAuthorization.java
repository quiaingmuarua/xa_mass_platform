package com.xa.mass.server.user;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Server-only exchange. Never follow redirects with credentials or accept an endpoint from the response. */
@Component
final class ExternalAuthorization {
    private static final String GOOGLE = "https://accounts.google.com";
    private static final String GITHUB = "https://github.com/login/oauth/";
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final Semaphore exchanges = new Semaphore(16);

    ExternalAuthorization(ObjectMapper mapper, LoginProviders providers) {
        this.mapper = mapper;
        http = providers.names().isEmpty() ? null : HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    String authorize(String name, LoginProviders.Client client, String state, String verifier, String nonce) {
        boolean google = name.equals("google");
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                java.util.HexFormat.of().parseHex(UserDirectory.hash(verifier)));
        return (google ? GOOGLE + "/o/oauth2/v2/auth" : GITHUB + "authorize") + "?"
                + form(Map.of("response_type", "code", "client_id", client.id(), "redirect_uri", client.redirect(),
                        "state", state, "code_challenge", challenge, "code_challenge_method", "S256"))
                + (google ? "&scope=openid+profile&nonce=" + nonce : "&scope=");
    }

    UserDirectory.Identity exchange(String name, LoginProviders.Client client, String code,
                                    String verifier, String nonce) throws Exception {
        if (!exchanges.tryAcquire()) throw new IllegalStateException();
        try {
            boolean google = name.equals("google");
            var body = form(Map.of("client_id", client.id(), "client_secret", client.secret(), "redirect_uri", client.redirect(),
                    "code", code, "code_verifier", verifier, "grant_type", "authorization_code"));
            var token = mapper.readTree(send(google ? "https://oauth2.googleapis.com/token" : GITHUB + "access_token", body, null));
            if (token.has("error")) throw new IllegalArgumentException();
            if (google) {
                var jwt = SignedJWT.parse(required(token, "id_token"));
                var keys = JWKSet.parse(send("https://www.googleapis.com/oauth2/v3/certs", null, null));
                return google(jwt, keys, client.id(), nonce, Instant.now());
            }
            if (!"bearer".equalsIgnoreCase(required(token, "token_type"))) throw new IllegalArgumentException();
            var profile = mapper.readTree(send("https://api.github.com/user", null, required(token, "access_token")));
            if (!profile.path("id").isIntegralNumber() || !profile.path("id").canConvertToLong()
                    || profile.path("id").asLong() <= 0) throw new IllegalArgumentException();
            return identity("github", profile.path("id").asString(), required(profile, "login"), Instant.now());
        } finally {
            exchanges.release();
        }
    }

    static UserDirectory.Identity google(SignedJWT jwt, JWKSet keys, String clientId, String nonce, Instant now) throws Exception {
        var header = jwt.getHeader();
        if (!JWSAlgorithm.RS256.equals(header.getAlgorithm()) || header.getKeyID() == null
                || !(keys.getKeyByKeyId(header.getKeyID()) instanceof RSAKey key)
                || !jwt.verify(new RSASSAVerifier(key.toRSAPublicKey()))) throw new IllegalArgumentException();
        var claims = jwt.getJWTClaimsSet();
        var azp = claims.getStringClaim("azp");
        if (!Set.of(GOOGLE, "accounts.google.com").contains(claims.getIssuer())
                || !claims.getAudience().contains(clientId)
                || (azp != null || claims.getAudience().size() > 1) && !clientId.equals(azp)
                || !nonce.equals(claims.getStringClaim("nonce"))
                || claims.getExpirationTime() == null || !now.isBefore(claims.getExpirationTime().toInstant())
                || claims.getIssueTime() == null || claims.getIssueTime().toInstant().isAfter(now.plusSeconds(60))
                || claims.getIssueTime().toInstant().isBefore(now.minusSeconds(660))
                || claims.getNotBeforeTime() != null && now.isBefore(claims.getNotBeforeTime().toInstant()))
            throw new IllegalArgumentException();
        return identity("google", claims.getSubject(), claims.getStringClaim("name"), now);
    }

    private static UserDirectory.Identity identity(String name, String subject, String label, Instant now) {
        if (subject == null || subject.isBlank() || subject.length() > 255) throw new IllegalArgumentException();
        if (label == null || label.isBlank() || label.length() > 120 || label.chars().anyMatch(Character::isISOControl))
            label = name;
        return new UserDirectory.Identity(name, subject, now.toEpochMilli(), label);
    }

    private static String required(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isString() || value.asString().isBlank()) throw new IllegalArgumentException();
        return value.asString();
    }

    private String send(String url, String body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json").header("User-Agent", "XA-Mass");
        if (body != null) request.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200 || response.body().length() > 262144) throw new IllegalArgumentException();
        return response.body();
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
