package com.xa.mass.worker.javase;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** An explicit offline disclosure. Bind the exact ASCII request URI without sending it to the Runtime. */
public record ChannelReview(String definitionId, long definitionRevision, String addressMode,
                            String endpointDigest, String authentication,
                            Map<String, String> modelMapping, String fingerprint,
                            Map<String, Evidence> protocols) {
    public record Evidence(String addressMode, String endpointDigest, String authentication,
                           Map<String, String> modelMapping) {
        public Evidence { modelMapping = Map.copyOf(modelMapping); }
    }

    public ChannelReview {
        if (protocols == null) modelMapping = Map.copyOf(modelMapping);
        else {
            if (protocols.size() < 2 || modelMapping != null || addressMode != null
                    || endpointDigest != null || authentication != null) throw ProviderConfig.invalid("review");
            ApiProviderConfig.checkProtocols(protocols);
            protocols = Map.copyOf(protocols);
        }
    }

    Map<String,Evidence> routes() {
        if (protocols != null) return protocols;
        String protocol = fingerprint.startsWith("v2:") ? ApiProviderConfig.RESPONSES : ApiProviderConfig.MESSAGES;
        return Map.of(protocol, new Evidence(addressMode, endpointDigest, authentication, modelMapping));
    }

    static final String PROPERTY = "llm.channelFingerprint";

    static String endpointDigest(URI endpoint) {
        return digest(endpoint.toASCIIString());
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    // These fields and model tokens cannot contain a newline. Sort by actual ID, not file order.
    static String fingerprint(String protocol, String id, long revision, String mode, String endpointDigest,
                              String authentication, Map<String, String> mapping) {
        // Deployed Messages approvals must keep their exact fingerprint.
        boolean responses = ApiProviderConfig.RESPONSES.equals(protocol);
        var fields = new StringBuilder(responses ? "xa-llm-channel-v2\nopenai_responses\n" : "xa-llm-channel-v1\n").append(id).append('\n')
                .append(revision).append('\n').append(mode).append('\n')
                .append(endpointDigest).append('\n').append(authentication).append('\n');
        new TreeMap<>(mapping).forEach((model, upstream) -> fields.append(model).append('\n')
                .append(upstream).append('\n'));
        return (responses ? "v2:" : "v1:") + digest(fields.toString());
    }

    static String fingerprint(String id, long revision, Map<String,Evidence> routes) {
        if (routes.size() == 1) {
            var item = routes.entrySet().iterator().next();
            var e = item.getValue();
            return fingerprint(item.getKey(), id, revision, e.addressMode, e.endpointDigest, e.authentication, e.modelMapping);
        }
        // Each component is the digest of a complete, sorted single-protocol review.
        var value = new StringBuilder("xa-llm-channel-v3\n").append(id).append('\n').append(revision).append('\n');
        new TreeMap<>(routes).forEach((protocol, e) -> value.append(protocol).append('\n')
                .append(fingerprint(protocol, id, revision, e.addressMode, e.endpointDigest, e.authentication,
                        e.modelMapping)).append('\n'));
        return "v3:" + digest(value.toString());
    }

    static ChannelReview capture(ApiProviderConfig c) {
        var routes = new TreeMap<String,Evidence>();
        c.protocols.forEach((protocol, route) -> routes.put(protocol, new Evidence(route.addressMode(),
                endpointDigest(route.endpoint()), route.authentication(), route.modelMapping())));
        String fingerprint = fingerprint(c.definitionId, c.definitionRevision, routes);
        if (routes.size() == 1) {
            var e = routes.firstEntry().getValue();
            return new ChannelReview(c.definitionId, c.definitionRevision, e.addressMode, e.endpointDigest,
                    e.authentication, e.modelMapping, fingerprint, null);
        }
        return new ChannelReview(c.definitionId, c.definitionRevision, null, null, null, null, fingerprint, routes);
    }

    @Override public String toString() { return "ChannelReview[redacted]"; }
}
