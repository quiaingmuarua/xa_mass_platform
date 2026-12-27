package com.xa.mass.server.api;

import com.xa.mass.server.testing.TaskCallers;
import com.xa.mass.server.user.UserDirectory;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class HttpIngressFilterTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final AccessKeyFilter keys = new AccessKeyFilter(TaskCallers.directory(
            new UserDirectory.User("1000", "Admin", "admin", List.of())), mapper);
    private final HttpIngressFilter portal = new HttpIngressFilter(keys, URI.create("https://console.example:9443"), 0);
    private final HttpIngressFilter preview = new HttpIngressFilter(keys, URI.create("https://localhost:9443"), 18500);

    private MockHttpServletRequest request(String host) {
        var req = new MockHttpServletRequest("GET", "/api/v1/me");
        req.setRemoteAddr("127.0.0.1");
        req.setLocalAddr("127.0.0.1");
        req.setLocalPort(18500);
        req.addHeader("Host", host);
        return req;
    }

    private MockHttpServletRequest forwarded(String host) {
        var req = request(host);
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("X-Forwarded-Host", host);
        req.addHeader("X-Forwarded-Port", "9443");
        req.addHeader("X-Forwarded-For", "192.0.2.1");
        return req;
    }

    // An accepted request still has to authenticate. Refused requests must not reach the caller resolver.
    private void check(HttpIngressFilter filter, MockHttpServletRequest req, int expected) throws Exception {
        var res = new MockHttpServletResponse();
        req.removeAttribute(AccessKeyFilter.CALLER_ATTRIBUTE);
        new RequestIdFilter().doFilter(req, res, (r, s) -> filter.doFilter(r, s, (rr, ss) ->
                keys.doFilter(rr, ss, (u, v) -> res.setStatus(204))));
        assertThat(res.getStatus()).isEqualTo(expected);
        if (expected == 403) {
            assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
            assertThat(req.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE)).isNull();
            var body = mapper.readTree(res.getContentAsString());
            assertThat(body.get("code").asInt()).isEqualTo(18023);
            assertThat(body.get("requestId").asString()).isEqualTo(res.getHeader("X-Request-Id"));
        }
    }

    @Test void localPreviewUsesActualSocketAndOriginalBrowserAuthority() throws Exception {
        for (String host : List.of("127.0.0.1:18500", "127.0.0.1:5173", "127.0.0.1:4173")) {
            var req = request(host);
            req.addHeader("Origin", "http://" + host);
            req.addHeader("Sec-Fetch-Site", "same-origin");
            check(preview, req, 401);
            check(portal, request(host), 403);
        }
        check(preview, forwarded("localhost"), 401);
        check(preview, request("localhost:18500"), 403);
        check(preview, request("external.example:18500"), 403);
        var req = request("127.0.0.1:18500");
        req.setRemoteAddr("192.0.2.1");
        check(preview, req, 403);
        req.setRemoteAddr("127.0.0.1");
        req.setLocalPort(18501);
        check(preview, req, 403);
    }

    @Test void portalRejectsUntrustedAndAmbiguousForwardingBeforeAuthentication() throws Exception {
        check(portal, forwarded("console.example"), 401);
        var nativeTls = request("console.example:9443");
        nativeTls.setSecure(true);
        check(portal, nativeTls, 401);
        check(portal, forwarded("other.example"), 403);
        var req = forwarded("console.example");
        req.setRemoteAddr("192.0.2.1");
        check(portal, req, 403);
        req = request("console.example");
        req.addHeader("X-Forwarded-Proto", "https");
        check(portal, req, 403);
        for (String name : List.of("Forwarded", "Host", "X-Forwarded-Proto", "X-Forwarded-For",
                "X-Forwarded-Host", "X-Forwarded-Port", "X-Forwarded-Ssl", "X-Forwarded-Prefix")) {
            var conflict = forwarded("console.example");
            conflict.addHeader(name, "https");
            check(portal, conflict, 403);
        }
        var wrongPort = forwarded("console.example");
        wrongPort.removeHeader("X-Forwarded-Port");
        wrongPort.addHeader("X-Forwarded-Port", "443");
        check(portal, wrongPort, 403);
    }

    @Test void protectsReadsAndMutationsWithoutRequiringBrowserHeadersFromSdk() throws Exception {
        for (String method : List.of("GET", "POST")) {
            for (var filter : List.of(portal, preview)) {
                var req = filter == portal ? forwarded("console.example") : request("127.0.0.1:18500");
                req.setMethod(method);
                req.addHeader("Authorization", "Bearer xak_dev_1000");
                check(filter, req, 204);
                req.addHeader("Origin", "https://external.example");
                check(filter, req, 403);
                req.removeHeader("Origin");
                req.addHeader("Sec-Fetch-Site", "cross-site");
                check(filter, req, 403);
            }
        }
    }

    @Test void machineOperationsStayExactAndProviderSessionStillRequiresAuthentication() throws Exception {
        var session = request("127.0.0.1:18500");
        session.setRequestURI("/actuator/prometheus");
        check(portal, session, 204);
        session.setRequestURI("/actuator/health/readiness");
        check(portal, session, 204);
        session.setRequestURI("/api/v1/worker-provider/session");
        check(portal, session, 401);
        session.setMethod("POST");
        check(portal, session, 403);
        session.setRequestURI("/api/v1/worker-delivery/endpoint-managers/worker/commands:consume");
        check(portal, session, 204);
        session.setRequestURI("/api/v1/worker-delivery/endpoint-managers/worker/direct-calls");
        check(portal, session, 403);
    }
}
