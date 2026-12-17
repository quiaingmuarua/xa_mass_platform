package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import tools.jackson.databind.JsonNode;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name = ApiTags.USERS)
@ApiResponse(responseCode = "400", description = "Invalid user, role, Project or update",
        content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
public final class UserController {
    private final UserDirectory directory;
    public UserController(UserDirectory directory) { this.directory = directory; }

    @Capability("")
    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/me")
    @Operation(summary = "Read the authenticated user's role, Projects and Worker Provider qualification")
    public UserDirectory.CurrentUser me(@Parameter(hidden = true) TaskCaller caller) { return directory.current(caller); }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/users")
    @Operation(summary = "Read directory users; access-key presence only, never key material")
    public List<UserDirectory.UserView> users(@Parameter(hidden = true) TaskCaller caller) {
        caller.requirePermission("users.manage");
        return directory.users();
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/roles")
    @Operation(summary = "Read effective roles with users.manage")
    public List<UserDirectory.Role> roles(@Parameter(hidden = true) TaskCaller caller) {
        caller.requirePermission("users.manage");
        return directory.roles();
    }

    @PostMapping(value = "/roles", consumes = "application/json")
    @Operation(summary = "Create a restricted role (administrator with users.manage)",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = UserDirectory.NewRole.class))))
    @ApiResponse(responseCode = "201", description = "Created role with effective capabilities",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = UserDirectory.Role.class)))
    @ApiResponse(responseCode = "409", description = "Unavailable role ID or directory conflict",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "503", description = "User storage unavailable",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public ResponseEntity<UserDirectory.Role> createRole(@Parameter(hidden = true) TaskCaller caller,
            @Parameter(hidden = true) @RequestBody JsonNode body) {
        caller.requireAdmin();
        caller.requirePermission("users.manage");
        if (!body.isObject() || !body.path("id").isString() || !body.path("label").isString()
                || !body.path("permissions").isArray() || body.size() != (body.has("home") ? 4 : 3)
                || (body.has("home") && !body.path("home").isString()))
            throw invalidRole();
        var permissions = new java.util.ArrayList<String>();
        for (var item : body.path("permissions")) {
            if (!item.isString()) throw invalidRole();
            permissions.add(item.asString());
        }
        var input = new UserDirectory.NewRole(body.path("id").asString(), body.path("label").asString(),
                permissions, body.has("home") ? body.path("home").asString() : null);
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(directory.createRole(caller, input));
    }

    private static ServerException invalidRole() {
        return new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "users.createRole", null, null);
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @PostMapping("/users")
    @Operation(summary = "Add a user without an access key. Administrators can grant Worker Provider access.")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView create(@Parameter(hidden = true) TaskCaller caller, @jakarta.validation.Valid @RequestBody UserDirectory.User input) {
        return directory.create(caller, input);
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @PutMapping("/users/{userId}")
    @Operation(summary = "Update another user's name, role and Projects. Administrators may set workerProvider; omit it to retain the grant.")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView update(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId,
            @jakarta.validation.Valid @RequestBody UserDirectory.UpdateUser input) {
        return directory.update(caller, userId, input);
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @PostMapping("/users/{userId}/access-key")
    @Operation(summary = "Issue another user's access key, replacing any previous key; the key is returned only once")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public ResponseEntity<UserDirectory.IssuedAccessKey> issueAccessKey(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(directory.issueAccessKey(caller, userId));
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @DeleteMapping("/users/{userId}/access-key")
    @Operation(summary = "Clear another user's access key; later requests with it are rejected")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView clearAccessKey(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId) {
        return directory.clearAccessKey(caller, userId);
    }
}
