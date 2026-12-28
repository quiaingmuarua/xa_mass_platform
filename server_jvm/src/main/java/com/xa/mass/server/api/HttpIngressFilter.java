package com.xa.mass.server.api;

import com.xa.mass.server.error.ServerErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.web.filter.OncePerRequestFilter;

/** Browser and API entry before authentication. The edge owns TLS and rewrites the proxy headers. */
public final class HttpIngressFilter extends OncePerRequestFilter {
    private static final Set<String> INTERNAL_GET = Set.of("/api/v1/worker-provider/session",
            "/actuator/health", "/actuator/health/readiness", "/actuator/health/liveness", "/actuator/prometheus");
    private final AccessKeyFilter keys;
    private final @Nullable URI portal;
    private final String portalPort;
    private final int previewPort;
    private final Set<String> localAuthorities;

    public HttpIngressFilter(AccessKeyFilter keys, @Nullable URI portal, int previewPort) {
        this.keys = keys;
        this.portal = portal;
        this.portalPort = portal == null || portal.getPort() < 0 ? "443" : Integer.toString(portal.getPort());
        this.previewPort = previewPort;
        // Vite forwards the browser's original Host on its two local development ports.
        localAuthorities = previewPort == 0 ? Set.of() : Set.copyOf(List.of(
                previewPort == 80 ? "127.0.0.1" : "127.0.0.1:" + previewPort,
                "127.0.0.1:5173", "127.0.0.1:4173"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!allows(request)) {
            response.setHeader("Cache-Control", "no-store");
            keys.reject(request, response, ServerErrorCode.HTTP_ORIGIN_DENIED, 403);
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean allows(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String method = request.getMethod();
        boolean api = path.startsWith("/api/") || request.getServletPath().startsWith("/api/");
        boolean loopback = "127.0.0.1".equals(request.getRemoteAddr()) && "127.0.0.1".equals(request.getLocalAddr());
        // Machine calls carry no browser origin. This exemption never bypasses access-key authentication.
        if (loopback && request.getHeader("Origin") == null && request.getHeader("Sec-Fetch-Site") == null
                && ("GET".equals(method) && INTERNAL_GET.contains(path)
                || path.startsWith("/api/v1/worker-") && AccessKeyFilter.exemptRequest(method, path))) return true;

        String host = request.getHeader("Host");
        if (host == null || !single(request, "Host", host) || request.getHeader("Forwarded") != null
                || request.getHeader("X-Forwarded-Ssl") != null || request.getHeader("X-Forwarded-Prefix") != null)
            return false;
        String origin;
        if (request.getHeader("X-Forwarded-Proto") != null) {
            String peer = request.getHeader("X-Forwarded-For");
            if (portal == null || !loopback || request.isSecure()
                    || peer == null || peer.isBlank() || peer.contains(",") || !single(request, "X-Forwarded-For", peer)
                    || !single(request, "X-Forwarded-Proto", "https")
                    || !portal.getHost().equalsIgnoreCase(host)
                    || !single(request, "X-Forwarded-Host", host)
                    || !single(request, "X-Forwarded-Port", portalPort))
                return false;
            origin = portal.toString();
        } else {
            if (request.getHeader("X-Forwarded-Host") != null || request.getHeader("X-Forwarded-Port") != null
                    || request.getHeader("X-Forwarded-For") != null) return false;
            if (request.isSecure()) {
                origin = "https://" + host;
                if (portal != null && !portal.toString().equalsIgnoreCase(origin)) return false;
            } else {
                if (!loopback || request.getLocalPort() != previewPort || !localAuthorities.contains(host)) return false;
                origin = "http://" + host;
            }
        }
        // Top-level navigation from another site is fine. Sensitive reads and mutations must be same-origin.
        if ("GET".equals(method) && AccessKeyFilter.callback(path)) return true;
        if (!api && ("GET".equals(method) || "HEAD".equals(method))) return true;
        String site = request.getHeader("Sec-Fetch-Site");
        if (site != null && (!single(request, "Sec-Fetch-Site", site)
                || !("same-origin".equalsIgnoreCase(site) || "none".equalsIgnoreCase(site)))) return false;
        return request.getHeader("Origin") == null || single(request, "Origin", origin);
    }

    private static boolean single(HttpServletRequest request, String name, String expected) {
        var values = request.getHeaders(name);
        return values.hasMoreElements() && expected.equals(values.nextElement()) && !values.hasMoreElements();
    }
}
