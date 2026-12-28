package com.xa.mass.server.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.testing.TaskCallers;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class BrowserLoginTest {
    private static final String ORIGIN = "https://console.example";
    private final UserDirectory directory = TaskCallers.directory(new UserDirectory.User("1000","Admin","admin", List.of()));
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final ExternalAuthorization oauth = mock(ExternalAuthorization.class);
    private final AtomicLong now = new AtomicLong();

    private BrowserLogin service(Path temp) throws Exception {
        var env = new MockEnvironment().withProperty("xa.mass.ingress.portal-origin", ORIGIN)
                .withProperty("xa.mass.authentication.public-origin", ORIGIN)
                .withProperty("xa.mass.authentication.github.enabled","true")
                .withProperty("xa.mass.authentication.github.client-id","test")
                .withProperty("xa.mass.authentication.github.client-secret-file",
                        Files.writeString(temp.resolve("secret"),"synthetic").toString());
        return new BrowserLogin(new LoginProviders(env), directory, oauth, now::get);
    }

    @Test void authorizationIsBrowserAndProviderBoundAndSingleUse(@TempDir Path temp) throws Exception {
        var service = service(temp);
        when(oauth.authorize(any(),any(),any(),any(),any())).thenAnswer(i -> i.getArgument(2));
        when(oauth.exchange(any(),any(),any(),any(),any())).thenThrow(new java.io.IOException("private"));
        var response = new MockHttpServletResponse();
        var start = new BrowserLogin.Start("login", "https://other.invalid");
        assertThatThrownBy(() -> service.start(request,response,"github",start)).isInstanceOf(ServerException.class);
        request.addHeader("Origin", ORIGIN);
        assertThatThrownBy(() -> service.start(request,response,"github",new BrowserLogin.Start("bind","llm")))
                .isInstanceOf(ServerException.class);
        request.setParameter("state",service.start(request,response,"github",start).url());
        request.setParameter("code","synthetic");
        assertThat(service.callback(request,response,"github")).endsWith("invalid");
        request.setCookies(response.getCookie("__Host-xa-mass-flow"));
        assertThat(service.callback(request,response,"google")).endsWith("invalid");
        assertThat(service.callback(request,response,"github")).isEqualTo("/?external=failed");
        assertThat(service.callback(request,response,"github")).endsWith("invalid");
        var next = new MockHttpServletResponse();
        request.setParameter("state",service.start(request,next,"github",start).url());
        request.setCookies(next.getCookie("__Host-xa-mass-flow"));
        now.addAndGet(Duration.ofMinutes(10).toNanos());
        assertThat(service.callback(request,next,"github")).endsWith("invalid");
        verify(oauth,times(1)).exchange(any(),any(),any(),any(),any());
        assertThat(service.session(request)).isNull();
    }

    @Test void readsArePinnedAndWritesAlsoRequireOriginAndCsrf(@TempDir Path temp) throws Exception {
        var service = service(temp);
        var issued = directory.sessions.issue("1000","github",null);
        request.setCookies(new Cookie("__Host-xa-mass-session", issued.token()));
        request.setMethod("GET");
        request.addHeader(BrowserLogin.INSTANCE,"stale");
        assertThatThrownBy(() -> service.authenticate(request)).isInstanceOf(ServerException.class);
        request.removeHeader(BrowserLogin.INSTANCE);
        request.addHeader(BrowserLogin.INSTANCE,issued.login().instance());
        assertThat(service.authenticate(request).userId()).isEqualTo("1000");
        request.setMethod("POST");
        request.addHeader("Origin", ORIGIN);
        assertThatThrownBy(() -> service.authenticate(request)).isInstanceOf(ServerException.class);
        request.addHeader(BrowserLogin.CSRF,issued.login().csrf());
        assertThat(service.authenticate(request).userId()).isEqualTo("1000");
        request.removeHeader("Origin");
        request.addHeader("Origin","https://foreign.example");
        assertThatThrownBy(() -> service.authenticate(request)).isInstanceOf(ServerException.class);
    }
}
