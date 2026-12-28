package com.xa.mass.server.api;

import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.user.BrowserLogin;
import com.xa.mass.server.worker.preparation.WorkerProviderAdmission;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * The one front door for {@code /api/**}. Explicit Bearer and session requests are mutually exclusive.
 * Cookies alone never authorize a business operation.
 * An applicant's supplied login must be valid. Authorization remains with each operation.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public final class AccessKeyFilter extends OncePerRequestFilter {
    public static final String CALLER_ATTRIBUTE = "com.xa.mass.server.api.AccessKeyFilter.caller";
    private static final String SEGMENT = "[A-Za-z0-9_.:-]+";
    public static final List<Exemption> EXEMPTIONS = List.of(
            new Exemption("POST", "/api/v1/projects/chat/invitations/preview"),
            new Exemption("POST", "/api/v1/projects/chat/invitations/activate"),
            new Exemption("GET", "/api/v1/projects/{projectId}/enrollments/availability"),
            new Exemption("POST", "/api/v1/projects/{projectId}/enrollments/request"),
            new Exemption("POST", "/api/v1/projects/{projectId}/enrollments/status"),
            new Exemption("POST", "/api/v1/projects/{projectId}/enrollments/claim"),
            new Exemption("POST", "/api/v1/worker-groups/{workerGroupId}/workers:prepare"),
            new Exemption("POST", "/api/v1/worker-groups/{workerGroupId}/workers:prepare-batch"),
            new Exemption("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/workers/{workerId}/commands:poll"),
            new Exemption("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/workers/{workerId}/results"),
            new Exemption("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/commands:consume"),
            new Exemption("POST", "/api/v1/worker-delivery/endpoint-managers/{endpointManagerId}/results:append"));

    public static final String APPLICATION_KEY_REVISION = AccessKeyFilter.class.getName() + ".applicationKeyRevision";
    public static final String APPLICATION_KEY = AccessKeyFilter.class.getName() + ".applicationKey";

    /** A scoped credential cannot authenticate any other operation, even for an administrator. */
    public interface ApplicationKey {
        record Identity(String userId, String keyId, long secretRevision) {}
        String prefix();
        boolean admits(String method, String path);
        Identity resolve(String token);
    }

    private ApplicationKey application;
    @org.springframework.beans.factory.annotation.Autowired
    private BrowserLogin browser;

    public static boolean callback(String path) {
        return path.equals("/api/v1/auth/github/callback") || path.equals("/api/v1/auth/google/callback");
    }

    private static boolean publicLogin(String method, String path) {
        return "GET".equals(method) && (callback(path) || path.equals("/api/v1/auth/providers") || path.equals("/api/v1/auth/session"))
                || "POST".equals(method) && (path.equals("/api/v1/auth/github/start") || path.equals("/api/v1/auth/google/start"));
    }

    private static boolean marked(HttpServletRequest request) {
        return request.getHeader(BrowserLogin.INSTANCE) != null || request.getHeader(BrowserLogin.CSRF) != null;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void application(ApplicationKey application) {
        this.application = application;
    }

    private final UserDirectory directory;
    private java.util.function.BooleanSupplier admitting = () -> true;

    @org.springframework.beans.factory.annotation.Autowired
    void admission(com.xa.mass.server.assembly.controlplane.RuntimeDatabase database) {
        admitting = database::admitting;
    }
    private final ObjectMapper mapper;
    private final WorkerProviderAdmission providers;
    private volatile ApiErrorObserver errorObserver = ApiErrorObserver.NOOP;

    public AccessKeyFilter(UserDirectory directory, ObjectMapper mapper) {
        this(directory, mapper, new WorkerProviderAdmission(""));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AccessKeyFilter(UserDirectory directory, ObjectMapper mapper, WorkerProviderAdmission providers) {
        this.directory = directory;
        this.mapper = mapper;
        this.providers = providers;
    }

    public void setErrorObserver(ApiErrorObserver errorObserver) {
        this.errorObserver = Objects.requireNonNull(errorObserver, "errorObserver");
    }

    /** Exact method and route-template comparison, used by OpenAPI documentation. */
    public static boolean exemptTemplate(String method, String template) {
        if ("GET".equalsIgnoreCase(method) && (template.equals("/api/v1/auth/{provider}/callback")
                || template.equals("/api/v1/auth/session") || template.equals("/api/v1/auth/providers"))) return true;
        return EXEMPTIONS.stream().anyMatch(exemption -> exemption.method().equalsIgnoreCase(method)
                && exemption.template().equals(template));
    }

    static boolean exemptRequest(String method, String path) {
        return publicLogin(method, path) || EXEMPTIONS.stream().anyMatch(exemption -> exemption.method().equals(method)
                && exemption.pattern().matcher(path).matches());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.equals("/api") && !path.startsWith("/api/")) {
            // The container may have decoded a segment or removed a path parameter before mapping.
            String mapped = request.getServletPath();
            return !mapped.equals("/api") && !mapped.startsWith("/api/");
        }
        if (marked(request) || path.startsWith("/api/v1/auth/")) return false;
        if ("POST".equals(request.getMethod()) && (providers.requiresKey(path)
                || request.getHeader("Authorization") != null && isPrepare(path))) return false;
        if (!exemptRequest(request.getMethod(), path)) return false;
        // Anonymous application or authenticated opt-in. Never downgrade a supplied credential to anonymous.
        if (path.startsWith("/api/v1/projects/"))
            return request.getHeader("Authorization") == null && request.getHeader("x-api-key") == null;
        if (application != null && request.getHeader("Authorization") != null) {
            String value = bearer(request);
            return value != null && !value.startsWith(application.prefix());
        }
        return true;
    }

    static boolean isPrepare(String path) {
        return path.startsWith("/api/v1/worker-groups/") && (path.endsWith("/workers:prepare")
                || path.endsWith("/workers:prepare-batch"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!admitting.getAsBoolean()) {
            reject(request,response,ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,503);
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean login = publicLogin(request.getMethod(), path);
        if (marked(request) || login || path.startsWith("/api/v1/me/identities")) response.setHeader("Cache-Control", "no-store");
        if (login && !marked(request) && request.getHeader("Authorization") == null && request.getHeader("x-api-key") == null) {
            chain.doFilter(request, response);
            return;
        }
        final TaskCaller caller;
        try {
            String token = bearer(request);
            if (login && !path.endsWith("/start")) {
                reject(request, response, ServerErrorCode.UNAUTHENTICATED, 401);
                return;
            }
            if (marked(request)) {
                if (browser == null || request.getHeader("Authorization") != null || request.getHeader("x-api-key") != null
                        || path.startsWith("/api/v1/worker-delivery/") || path.startsWith("/api/v1/worker-provider/")
                        || isPrepare(path) || application != null && application.admits(request.getMethod(), path)) {
                    reject(request, response, ServerErrorCode.UNAUTHENTICATED, 401);
                    return;
                }
                caller = browser.authenticate(request);
            } else if (application != null && token != null && token.startsWith(application.prefix())) {
                if (!application.admits(request.getMethod(), path) || request.getHeader("x-api-key") != null) {
                    reject(request, response, ServerErrorCode.UNAUTHENTICATED, 401);
                    return;
                }
                ApplicationKey.Identity key;
                try {
                    key = application.resolve(token);
                } catch (IllegalStateException unavailable) {
                    reject(request, response, ServerErrorCode.USER_DIRECTORY_UNAVAILABLE, 503);
                    return;
                }
                if (key == null) {
                    reject(request, response, ServerErrorCode.UNAUTHENTICATED, 401);
                    return;
                }
                caller = directory.applicationCaller(key.userId());
                request.setAttribute(APPLICATION_KEY, key.keyId());
                request.setAttribute(APPLICATION_KEY_REVISION, key.secretRevision());
            } else {
                caller = directory.authenticate(token);
            }
        } catch (ServerException failure) {
            if (failure.errorCode() != ServerErrorCode.UNAUTHENTICATED) throw failure;
            reject(request, response, ServerErrorCode.UNAUTHENTICATED, HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        request.setAttribute(CALLER_ATTRIBUTE, caller);
        chain.doFilter(request, response);
    }

    private static String bearer(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Authorization"));
        if (values.size() != 1) return null;
        String value = values.get(0);
        if (value == null || value.length() < 8 || !value.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) return null;
        return value.substring(7);
    }

    void reject(HttpServletRequest request, HttpServletResponse response, ServerErrorCode error,
            int status) throws IOException {
        try {
            errorObserver.onError(error, status);
        } catch (RuntimeException ignored) {
            // Best-effort telemetry must never alter authentication responses.
        }
        Object requestId = request.getAttribute(RequestIdFilter.ATTRIBUTE_NAME);
        var body = new ApiErrorResponse(error.code(), error.defaultMessage(),
                requestId instanceof String value ? value : null, null);
        response.setStatus(status);
        if (status == 401) response.setHeader("WWW-Authenticate", "Bearer");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
    }

    public record Exemption(String method, String template, Pattern pattern) {
        Exemption(String method, String template) {
            this(method, template, Pattern.compile(String.join(SEGMENT,
                    java.util.Arrays.stream(template.split("\\{[^}]+}", -1)).map(Pattern::quote).toList())));
        }
    }
}
