package com.xa.mass.server.api.v1.controller;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.Enrollments;
import com.xa.mass.server.user.ProjectEnrollment;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Tag(name = ApiTags.USERS)
@ApiResponse(responseCode ="400", description ="Invalid enrollment", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="401", description ="Invalid supplied identity", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="403", description ="Denied for this Project", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="404", description ="Unavailable or expired", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="409", description ="Stale or already claimed", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="429", description ="Request limit reached", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@ApiResponse(responseCode ="503", description ="Directory unavailable", content = @Content(schema = @Schema(implementation = ApiErrorResponse.class)))
@RequestMapping("/api/v1/projects/{projectId}/enrollments")
public final class EnrollmentController {
    private final Enrollments enrollments;
    public EnrollmentController(Enrollments enrollments) { this.enrollments = enrollments; }

    public record Applicant(@NotNull @Pattern(regexp ="[1-9a-z][0-9a-z]{3,8}") String userId,
                            @NotNull @Size(min = 1, max = 80) String displayName) {
        @JsonAnySetter public void unknown(String name, Object value) { throw new IllegalArgumentException("Unknown field"); }
    }
    public record Approval(@NotNull @Pattern(regexp ="[A-Za-z0-9_-]{12}") String code,
                           @NotNull @Size(max = 128) String offer, @NotNull @Size(max = 128) String revision) {
        @JsonAnySetter public void unknown(String name, Object value) { throw new IllegalArgumentException("Unknown field"); }
    }
    public record Claim(@NotNull @Pattern(regexp ="[A-Za-z0-9_-]{12}") String code,
                        @NotNull @Pattern(regexp ="[A-Za-z0-9_-]{43}") String secret, @Size(max = 128) String revision) {
        @JsonAnySetter public void unknown(String name, Object value) { throw new IllegalArgumentException("Unknown field"); }
        @Override public String toString() { return "Claim[redacted]"; }
    }

    private static @Nullable TaskCaller applicant(HttpServletRequest request) {
        return (TaskCaller) request.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE);
    }
    private static <T> ResponseEntity<T> result(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    public record Availability(boolean enabled) {}

    @ApiResponse(responseCode = "200", description = "Public enrollment availability")
    @GetMapping("/availability") @Capability("")
    @Operation(summary = "Is customer enrollment open for this Project?")
    public ResponseEntity<Availability> availability(@PathVariable String projectId) {
        return result(new Availability(enrollments.available(projectId)));
    }

    @ApiResponse(responseCode ="200", description ="Current enrollment result")
    @PostMapping("/request") @Capability("")
    @Operation(summary ="Request enrollment for 15 minutes. Keep the one-time claim secret in this tab. Sign in to join with an existing account.")
    public ResponseEntity<Enrollments.Started> request(@PathVariable String projectId,
            @Valid @RequestBody Applicant body, HttpServletRequest request) {
        return result(enrollments.request(projectId, applicant(request), body.userId(), body.displayName()));
    }

    @ApiResponse(responseCode ="200", description ="Current enrollment result")
    @GetMapping("/offers") @Capability("customers.create")
    @Operation(summary ="Read only this agent's currently authorized Project offers")
    public ResponseEntity<List<ProjectEnrollment.Offer>> offers(@PathVariable String projectId,
            @Parameter(hidden = true) TaskCaller caller) {
        return result(enrollments.offers(projectId, caller));
    }

    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @ApiResponse(responseCode ="204", description ="Approved", content = @Content)
    @PostMapping("/confirm") @Capability("customers.create")
    @Operation(summary ="Approve a pending request as the authenticated agent. Never issues a credential.")
    public ResponseEntity<Void> confirm(@PathVariable String projectId, @Parameter(hidden = true) TaskCaller caller,
            @Valid @RequestBody Approval body) {
        enrollments.confirm(projectId, caller, body.code(), body.offer(), body.revision());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ApiResponse(responseCode ="200", description ="Current enrollment result")
    @PostMapping("/status") @Capability("")
    @Operation(summary ="Check this applicant's request, including after a lost response. Never returns a login key.")
    public ResponseEntity<Enrollments.Status> status(@PathVariable String projectId,
            @Valid @RequestBody Claim body, HttpServletRequest request) {
        return result(enrollments.status(projectId, applicant(request), body.code(), body.secret()));
    }

    @ApiResponse(responseCode ="200", description ="Current enrollment result")
    @PostMapping("/claim") @Capability("")
    @Operation(summary ="Accept a reviewed grant once. Only a new account receives a login key. Never retry automatically.")
    public ResponseEntity<UserDirectory.IssuedAccessKey> claim(@PathVariable String projectId,
            @Valid @RequestBody Claim body, HttpServletRequest request) {
        return result(enrollments.claim(projectId, applicant(request), body.code(), body.secret(), body.revision()));
    }
}
