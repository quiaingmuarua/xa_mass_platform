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
                            Map<String, String> modelMapping, String fingerprint) {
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

    static ChannelReview capture(ApiProviderConfig c) {
        var mode = c.hostAddress ? "host" : "fixed";
        var endpoint = endpointDigest(c.endpoint);
        return new ChannelReview(c.definitionId, c.definitionRevision, mode, endpoint, c.authentication,
                c.modelMapping, fingerprint(c.protocol(), c.definitionId, c.definitionRevision, mode, endpoint,
                c.authentication, c.modelMapping));
    }

    @Override public String toString() { return "ChannelReview[redacted]"; }
}
