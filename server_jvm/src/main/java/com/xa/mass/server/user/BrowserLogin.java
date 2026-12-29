package com.xa.mass.server.user;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import static com.xa.mass.server.user.BrowserSessions.random;

/** Existing sign-in, explicit identity linking, and a tab-bound proposal for invited enrollment. */
@Service
public final class BrowserLogin {
    private static final String COOKIE = "__Host-xa-mass-session";
    private static final String FLOW = "__Host-xa-mass-flow";
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    public static final String INSTANCE = "X-XA-Login";
    public static final String CSRF = "X-XA-CSRF";
    private final LoginProviders providers;
    private final UserDirectory users;
    private final BrowserSessions sessions;
    private final ExternalAuthorization oauth;
    private final java.util.function.LongSupplier now;
    private final LinkedHashMap<String, Flow> pending = new LinkedHashMap<>();

    public record Start(String purpose, String workspace, String invitation) {
        public Start(String purpose, String workspace) { this(purpose,workspace,null); }
        @Override public String toString() { return "LoginStart"; }
    }
    public record Location(String url) {}
    public record Session(String userId, String provider, String instance, String csrf, long expiresAt) {
        @Override public String toString() { return "Session"; }
    }
    public record Link(String provider, String displayLabel, long linkedAt) {}
    public record Methods(boolean hasAccessKey, List<Link> identities, Link pending) {}
    private record Flow(String provider, String state, String verifier, String nonce, String destination,
                        String userId, String credential, String intent, long limit, String invitation, UserDirectory.Identity proposal) {
        @Override public String toString() { return "Authorization"; }
    }

    @org.springframework.beans.factory.annotation.Autowired
    BrowserLogin(LoginProviders providers, UserDirectory users, ExternalAuthorization oauth) {
        this(providers, users, oauth, System::nanoTime);
    }

    BrowserLogin(LoginProviders providers, UserDirectory users, ExternalAuthorization oauth,
                 java.util.function.LongSupplier now) {
        this.now = now;
        this.providers = providers;
        this.users = users;
        this.sessions = users.sessions;
        this.oauth = oauth;
    }

    public Set<String> providers() { return providers.names(); }

    public TaskCaller authenticate(HttpServletRequest request) {
        var token = cookie(request, COOKIE);
        var login = sessions.lookup(token);
        if (login == null || !single(request, INSTANCE, login.instance())) throw invalid();
        if (!"GET".equals(request.getMethod()) && (!origin(request) || !single(request, CSRF, login.csrf()))) throw invalid();
        var caller = users.applicationCaller(login.userId());
        // A disable, role change or unlink racing this read must not pair an old session with new grants.
        if (sessions.lookup(token) != login) throw invalid();
        return caller;
    }

    public Session session(HttpServletRequest request) {
        var login = sessions.lookup(cookie(request, COOKIE));
        if (login == null) return null;
        return new Session(login.userId(), login.provider(), login.instance(), login.csrf(), login.expiresAt());
    }

    public void logout(HttpServletRequest request, HttpServletResponse response, TaskCaller caller, boolean all) {
        if (all) sessions.revoke(caller.userId(), null);
        if (request.getHeader(INSTANCE) != null) {
            sessions.logout(cookie(request, COOKIE));
            setCookie(response, COOKIE, "", Duration.ZERO);
        } else if (!all) throw invalid();
        synchronized (pending) {
            var flow = current(request);
            if (flow != null && caller.userId().equals(flow.userId())) pending.remove(cookie(request, FLOW));
        }
    }

    public Location start(HttpServletRequest request, HttpServletResponse response, String provider, Start start) {
        var client = providers.get(provider);
        var caller = (TaskCaller) request.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE);
        boolean bind = "bind".equals(start.purpose());
        boolean invite = "invite".equals(start.purpose());
        if (client == null || !origin(request) || bind != (caller != null)
                || !bind && !invite && !"login".equals(start.purpose())
                || invite && (!"llm".equals(start.workspace()) || !users.enrollmentEnabled("chat")
                || start.invitation()==null || !start.invitation().matches("[a-zA-Z0-9_-]{43}"))) throw invalid();
        String destination = "llm".equals(start.workspace()) ? "/llm/" : "/";
        String intent = request.getHeader("X-XA-Binding");
        if ((bind || invite) && (intent == null || !intent.matches("[a-zA-Z0-9_-]{32,100}"))) throw invalid();
        var flow = new Flow(provider, random(), random(), random(), invite ? "/llm/invite" : destination,
                bind ? caller.userId() : null, bind ? credential(request) : invite ? browser(request) : null,
                bind || invite ? intent : null, now.getAsLong() + TIMEOUT.toNanos(),
                invite ? UserDirectory.hash(start.invitation()) : null,null);
        String handle = random();
        synchronized (pending) {
            pending.remove(cookie(request, FLOW));
            clean();
            if (pending.size() >= 4096) throw new ServerException(ServerErrorCode.USER_DIRECTORY_UNAVAILABLE,
                    "browserLogin.start", null, null);
            pending.put(handle, flow);
        }
        setCookie(response, FLOW, handle, TIMEOUT);
        return new Location(oauth.authorize(provider, client, flow.state(), flow.verifier(), flow.nonce()));
    }

    public String callback(HttpServletRequest request, HttpServletResponse response, String provider) {
        String handle = cookie(request, FLOW);
        Flow flow;
        synchronized (pending) {
            flow = current(request);
            if (flow == null || flow.proposal() != null || !flow.provider().equals(provider)
                    || !flow.state().equals(parameter(request, "state"))) return "/?external=invalid";
            pending.remove(handle);
        }
        String result = flow.destination() + "?external=";
        String code = parameter(request, "code");
        if (request.getParameter("error") != null || code == null || code.isBlank()) return result + "cancelled";
        try {
            var verified = oauth.exchange(provider, providers.get(provider), code, flow.verifier(), flow.nonce());
            if (expired(flow)) return result + "invalid";
            boolean invite = flow.invitation() != null;
            if (invite && !flow.credential().equals(browser(request))) return result+"invalid";
            var issued = flow.userId()==null ? users.login(verified, cookie(request, COOKIE)) : null;
            if (flow.userId() != null || invite && issued == null) {
                String id = invite ? users.availableMemberId() : flow.userId();
                synchronized (pending) {
                    clean();
                    if (pending.size() >= 4096) return result + "busy";
                    pending.put(handle, new Flow(provider, null, null, null, flow.destination(), id,
                            flow.credential(), flow.intent(), flow.limit(),flow.invitation(),verified));
                }
                return result + (invite ? "invited" : "confirm");
            }
            if (issued == null) return result + "unlinked";
            setCookie(response, COOKIE, issued.token(), BrowserSessions.TTL);
            setCookie(response, FLOW, "", Duration.ZERO);
            return result + "signed";
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            // Remote errors, signed claims and callback parameters are never logged or reflected.
            return result + "failed";
        }
    }

    public Methods methods(HttpServletRequest request, TaskCaller caller) {
        var account = users.findUser(caller.userId());
        Link proposed = null;
        synchronized (pending) {
            var flow = current(request);
            if (matches(flow, caller, request)) proposed = link(flow.proposal());
        }
        return new Methods(account.hasAccessKey(), users.identities(caller.userId()).stream().map(BrowserLogin::link).toList(), proposed);
    }

    public Methods change(HttpServletRequest request, HttpServletResponse response, TaskCaller caller, String provider, boolean bind) {
        UserDirectory.Identity identity = null;
        if (bind) {
            synchronized (pending) {
                var flow = current(request);
                if (!matches(flow, caller, request) || !provider.equals(flow.provider())) throw invalid();
                identity = flow.proposal();
                pending.remove(cookie(request, FLOW));
            }
            setCookie(response, FLOW, "", Duration.ZERO);
        }
        users.identity(caller.userId(), provider, identity, () -> {
            // Revalidate the originally admitted credential inside the account publication lock.
            var authorization = request.getHeader("Authorization");
            var owner = authorization == null ? authenticate(request) : users.authenticate(authorization.substring(7));
            if (!owner.userId().equals(caller.userId())) throw invalid();
        });
        return methods(request, caller);
    }

    private static String browser(HttpServletRequest request) {
        return UserDirectory.hash(java.util.Objects.toString(cookie(request,COOKIE),""));
    }

    /** Only this Server can construct the proof. Neither an external subject nor the new account ID
     * can be picked by a request. The browser proof is checked again under the directory lock. */
    public final class Applicant {
        private final HttpServletRequest request;
        private final String userId;
        private final Flow flow;
        private Applicant(HttpServletRequest request,String id,Flow flow) {
            this.request=request;
            userId=id;
            this.flow=flow;
        }
        public String userId() { return userId; }
        public boolean existing() { return flow==null; }
        public String displayName() {
            return existing() ? users.findUser(userId).displayName() : flow.proposal().displayLabel();
        }
        private void revalidate() {
            if (existing()) {
                var key = request.getHeader("Authorization");
                var caller = key == null ? authenticate(request) : users.authenticate(key.substring(7));
                if (!userId.equals(caller.userId())) throw invalid();
            } else synchronized (pending) {
                if (current(request)!=flow || !flow.credential().equals(browser(request))) throw invalid();
            }
        }
        public void enroll(String name,String sponsor,java.math.BigDecimal gift,
                           com.xa.mass.server.credits.PlatformWallet wallets,
                           UserDirectory.InvitationWrite membership,Runnable publish) {
            users.invite("chat",userId,name,existing() ? null : flow.proposal(),this::revalidate,
                    sponsor,gift,wallets,membership,publish);
        }
        /** Login is a separate, recoverable step. Only the original, still-linked identity can sign in. */
        public boolean finish(HttpServletResponse response) {
            if (existing()) return true;
            synchronized (pending) {
                if (!pending.remove(cookie(request,FLOW),flow)) return false;
            }
            setCookie(response,FLOW,"",Duration.ZERO);
            try {
                var session = users.loginInvited(userId,flow.proposal(),cookie(request,COOKIE));
                if (session == null) return false;
                setCookie(response,COOKIE,session.token(),BrowserSessions.TTL);
                return true;
            } catch (IllegalStateException | ServerException unavailable) {
                return false;
            }
        }
    }

    public Applicant applicant(HttpServletRequest request,String invitation) {
        var caller=(TaskCaller) request.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE);
        if (caller!=null) return new Applicant(request,caller.userId(),null);
        if (!origin(request) || invitation==null) throw invalid();
        synchronized (pending) {
            var flow=current(request);
            if (flow==null || flow.proposal()==null || !UserDirectory.hash(invitation).equals(flow.invitation())
                    || !single(request,"X-XA-Binding",flow.intent()) || !flow.credential().equals(browser(request)))
                throw invalid();
            return new Applicant(request,flow.userId(),flow);
        }
    }

    private static Link link(UserDirectory.Identity identity) {
        return new Link(identity.provider(), identity.displayLabel(), identity.linkedAt());
    }

    private boolean matches(Flow flow, TaskCaller caller, HttpServletRequest request) {
        return flow != null && flow.invitation()==null && flow.proposal() != null && caller.userId().equals(flow.userId())
                && flow.credential().equals(credential(request)) && single(request, "X-XA-Binding", flow.intent());
    }

    private static String credential(HttpServletRequest request) {
        var key = request.getHeader("Authorization");
        return key == null ? request.getHeader(INSTANCE) : UserDirectory.hash(key);
    }

    private Flow current(HttpServletRequest request) {
        var flow = pending.get(cookie(request, FLOW));
        return flow == null || expired(flow) ? null : flow;
    }

    private boolean expired(Flow flow) { return now.getAsLong() - flow.limit() >= 0; }

    private void clean() {
        while (!pending.isEmpty() && expired(pending.firstEntry().getValue())) pending.pollFirstEntry();
        if (pending.size() >= 4096) pending.values().removeIf(this::expired);
    }

    private static void setCookie(HttpServletResponse response, String name, String value, Duration ttl) {
        response.addHeader("Set-Cookie", ResponseCookie.from(name, value).secure(true).httpOnly(true)
                .sameSite("Lax").path("/").maxAge(ttl).build().toString());
    }

    private static String cookie(HttpServletRequest request, String name) {
        String value = null;
        if (request.getCookies() != null) for (var cookie : request.getCookies()) {
            if (name.equals(cookie.getName())) {
                if (value != null) return null;
                value = cookie.getValue();
            }
        }
        return value;
    }

    private boolean origin(HttpServletRequest request) {
        return !providers.origin.isEmpty() && single(request, "Origin", providers.origin)
                && (request.getHeader("Sec-Fetch-Site") == null || single(request, "Sec-Fetch-Site", "same-origin"));
    }

    private static String parameter(HttpServletRequest request, String key) {
        var values = request.getParameterValues(key);
        return values != null && values.length == 1 ? values[0] : null;
    }

    private static boolean single(HttpServletRequest request, String key, String value) {
        return Collections.list(request.getHeaders(key)).equals(List.of(value));
    }

    private static ServerException invalid() {
        return new ServerException(ServerErrorCode.UNAUTHENTICATED, "browserLogin.authenticate", null, null);
    }
}
