package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.BrowserLogin;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name = ApiTags.USERS)
public final class LoginController {
    private final BrowserLogin login;
    public LoginController(BrowserLogin login) { this.login = login; }

    @GetMapping("/auth/providers")
    @Operation(summary = "Configured login providers, without client settings")
    public Set<String> providers() { return login.providers(); }

    @Capability("")
    @PostMapping("/auth/{provider}/start")
    @Operation(summary = "Start same-origin login or authenticated linking with a tab-bound X-XA-Binding intent")
    public BrowserLogin.Location start(HttpServletRequest request, HttpServletResponse response,
                                       @PathVariable String provider, @RequestBody BrowserLogin.Start start) {
        return login.start(request, response, provider, start);
    }

    @GetMapping("/auth/{provider}/callback")
    @Operation(summary = "Complete a single-use authorization with the original browser and provider")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "303", description = "Return to the same workbench")
    public void callback(HttpServletRequest request, HttpServletResponse response, @PathVariable String provider) {
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Location", login.callback(request, response, provider));
        response.setStatus(303);
    }

    @GetMapping("/auth/session")
    @Operation(summary = "Check this browser's session and obtain its request binding, never the cookie")
    public BrowserLogin.Session session(HttpServletRequest request) { return login.session(request); }

    @Capability("")
    @PostMapping("/auth/logout")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "End this browser session")
    public void logout(HttpServletRequest request, HttpServletResponse response, @Parameter(hidden = true) TaskCaller caller) {
        login.logout(request, response, caller, false);
    }

    @Capability("")
    @PostMapping("/auth/logout-all")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @Operation(summary = "End every browser session belonging to the caller")
    public void logoutAll(HttpServletRequest request, HttpServletResponse response, @Parameter(hidden = true) TaskCaller caller) {
        login.logout(request, response, caller, true);
    }

    @Capability("")
    @GetMapping("/me/identities")
    @Operation(summary = "List my login methods and any pending identity for this login and tab")
    public BrowserLogin.Methods identities(HttpServletRequest request, @Parameter(hidden = true) TaskCaller caller) {
        return login.methods(request, caller);
    }

    @Capability("")
    @PostMapping("/me/identities/{provider}/confirm")
    @ApiResponse(responseCode = "200", description = "Updated login methods")
    @ApiResponse(responseCode = "409", description = "An identity is already linked",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @Operation(summary = "Confirm the proposed identity for this login and tab")
    public BrowserLogin.Methods confirmIdentity(HttpServletRequest request, HttpServletResponse response,
            @Parameter(hidden = true) TaskCaller caller, @PathVariable String provider) {
        return login.change(request, response, caller, provider, true);
    }

    @Capability("")
    @DeleteMapping("/me/identities/{provider}")
    @ApiResponse(responseCode = "200", description = "Updated login methods")
    @ApiResponse(responseCode = "409", description = "Last login method",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @Operation(summary = "Unlink this identity and revoke its sessions, retaining another way to log in")
    public BrowserLogin.Methods unlinkIdentity(HttpServletRequest request, HttpServletResponse response,
            @Parameter(hidden = true) TaskCaller caller, @PathVariable String provider) {
        return login.change(request, response, caller, provider, false);
    }
}
