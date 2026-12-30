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
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Pattern;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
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

    private static <T> ResponseEntity<T> snapshot(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    @Capability("")
    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/me")
    @Operation(summary = "Read the authenticated user's effective permissions, Projects and Worker Provider qualification",
            description = "The ordinary member role follows assigned Projects. An empty assignment provides no "
                    + "business permissions. A chat-only member receives only chat.use.")
    public ResponseEntity<UserDirectory.CurrentUser> me(@Parameter(hidden = true) TaskCaller caller) {
        return snapshot(directory.current(caller));
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/users")
    @Operation(summary = "Read account scopes and projected permissions",
            description = "Check effectivePermissions together with enabled, allProjects and projectIds. "
                    + "A Project administrator can use a capability only within the assigned scope. "
                    + "Only access-key presence is returned.")
    public ResponseEntity<List<UserDirectory.UserView>> users(@Parameter(hidden = true) TaskCaller caller) {
        caller.requirePlatformManagement();
        caller.requirePermission("users.manage");
        return snapshot(directory.users());
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @GetMapping("/roles")
    @Operation(summary = "Read role templates with users.manage",
            description = "Use /me for admitted access and /users for the permissions of each account. "
                    + "An ordinary member can have zero or more Projects. The retired operator ID is reserved.")
    public ResponseEntity<List<UserDirectory.Role>> roles(@Parameter(hidden = true) TaskCaller caller) {
        caller.requirePlatformManagement();
        caller.requirePermission("users.manage");
        return snapshot(directory.roles());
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
        caller.requirePlatformManagement();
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

    public record NewUser(@NotBlank @Pattern(regexp = "[1-9a-z][0-9a-z]{3,8}") String userId,
                          @NotBlank @Size(max = 80) String displayName,
                          @NotBlank @Pattern(regexp = "[a-z][a-z0-9-]{2,47}") String role,
                          @NotNull @Size(max = 100) List<@NotBlank String> projectIds,
                          @JsonSetter(nulls = Nulls.AS_EMPTY) boolean workerProvider, @JsonSetter(nulls=Nulls.AS_EMPTY) boolean allProjects) {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void unexpected(String key, Object value) { throw new IllegalArgumentException("Unknown account field"); }
    }
    public record WorkerGrants(@NotNull @Size(max = 100) List<@NotBlank String> workerGroupIds,
                               @org.jspecify.annotations.Nullable @Size(max = 100) List<@NotBlank String> expectedWorkerGroupIds) {}

    @GetMapping("/worker-provider-groups")
    @Operation(summary = "List groups open to external Worker Providers. Administrator only.")
    @ApiResponse(responseCode = "200", description = "WorkerGroups open to external registration")
    public ResponseEntity<List<String>> providerGroups(@Parameter(hidden = true) TaskCaller caller) {
        return snapshot(directory.providerGroups(caller));
    }

    @PutMapping("/users/{userId}/worker-groups")
    @Operation(summary = "Replace another user's Worker group grants. An empty list revokes all grants.")
    @ApiResponse(responseCode = "200", description = "Current directory value")
    @ApiResponse(responseCode = "409", description = "Worker grants changed since the supplied expected set was read",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView workerGroups(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId,
                                               @Valid @RequestBody WorkerGrants input) {
        return directory.replaceWorkerGroups(caller, userId, input.workerGroupIds(), input.expectedWorkerGroupIds());
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @PostMapping("/users")
    @Operation(summary = "Add a user without an access key or Worker grants. Use the Worker groups operation to grant access.")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView create(@Parameter(hidden = true) TaskCaller caller, @Valid @RequestBody NewUser input) {
        if (input.workerProvider())
            throw new ServerException(ServerErrorCode.WORKER_GROUP_GRANTS_REQUIRED, "users.create", null, null);
        return directory.create(caller, new UserDirectory.User(input.userId(), input.displayName(), input.role(), input.projectIds(), List.of(), input.allProjects()));
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @PutMapping("/users/{userId}")
    @Operation(summary = "Update another user's name, role and Projects. Worker grants are managed separately.")
    @ApiResponse(responseCode = "409", description = "Directory is read-only, changed outside this Server, or the account still has named member grants (18031)",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView update(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId,
            @Valid @RequestBody UserDirectory.UpdateUser input) {
        return directory.update(caller, userId, input);
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @ApiResponse(responseCode = "409", description = "No available external login. Enable by issuing a new key",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    @PostMapping("/users/{userId}/enabled")
    @Operation(summary = "Disable an account and revoke logins, or restore an account with a usable external login")
    public UserDirectory.UserView enabled(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId,
                                         @Valid @RequestBody AccountState input) {
        return directory.setEnabled(caller, userId, input.enabled());
    }

    public record AccountState(@jakarta.validation.constraints.NotNull Boolean enabled) {}

    @ApiResponse(responseCode = "200", description = "Issued credential, shown once")
    @PostMapping("/users/{userId}/access-key")
    @Operation(summary = "Enable and issue another user's access key, replacing any previous key; the key is returned only once")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public ResponseEntity<UserDirectory.IssuedAccessKey> issueAccessKey(@Parameter(hidden = true) TaskCaller caller,
            @PathVariable String userId) {
        return snapshot(directory.issueAccessKey(caller, userId));
    }

    @ApiResponse(responseCode = "200", description = "Current directory value")
    @DeleteMapping("/users/{userId}/access-key")
    @Operation(summary = "With another login available, clear another user's access key; later requests with it are rejected")
    @ApiResponse(responseCode = "409", description = "Directory is read-only or changed outside this Server",
            content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
    public UserDirectory.UserView clearAccessKey(@Parameter(hidden = true) TaskCaller caller, @PathVariable String userId) {
        return directory.clearAccessKey(caller, userId);
    }
}
