package com.xa.mass.shortsse;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.BrowserLogin;
import com.xa.mass.server.user.Enrollments;
import com.xa.mass.worker.javase.Invitations;
import com.xa.mass.worker.javase.ManagedBuiltInChatHost.Failure;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Tag(name=ApiTags.TASKS)
public final class InvitationController {
    private final Invitations invitations;
    private final BrowserLogin login;
    private final Enrollments limits;

    InvitationController(Invitations invitations,BrowserLogin login,Enrollments limits) {
        this.invitations=invitations;
        this.login=login;
        this.limits=limits;
    }

    private static <T> ResponseEntity<T> result(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<SupplyController.SupplyError> failure(Failure e) {
        return ResponseEntity.status(e.status).cacheControl(CacheControl.noStore()).body(new SupplyController.SupplyError(e.reason));
    }

    @GetMapping("/llm/invitations")
    @Capability({"projects.manage","customers.create"})
    @Operation(summary="Read my invitation, eligible offers and available funding. Project managers manage direct enrollment.")
    public ResponseEntity<Invitations.InvitationManagement> invitations(@Parameter(hidden=true) TaskCaller caller) {
        return result(invitations.get(caller));
    }

    @PostMapping("/llm/invitations")
    @Capability({"projects.manage","customers.create"})
    @Operation(summary="Create or edit my invitation. Use revision zero to create. Shared wallet point amounts are decimal strings.")
    public ResponseEntity<Invitations.InvitationManagement> saveInvitation(@Parameter(hidden=true) TaskCaller caller,
            @RequestBody Invitations.InvitationSettings input) {
        return result(invitations.save(caller,input));
    }

    public record InvitationToggle(long revision, Boolean enabled) {}
    public record InvitationRotation(long revision) {}

    @PostMapping("/llm/invitations/enabled")
    @Capability({"projects.manage","customers.create"})
    @Operation(summary="Pause or resume my invitation without changing totals")
    public ResponseEntity<Invitations.InvitationManagement> toggleInvitation(@Parameter(hidden=true) TaskCaller caller,@RequestBody InvitationToggle input) {
        if (input.enabled==null) throw new Failure(400,"invalid_request");
        return result(invitations.update(caller,input.revision,input.enabled));
    }

    @PostMapping("/llm/invitations/rotate")
    @Capability({"projects.manage","customers.create"})
    @Operation(summary="Replace my invitation link. The previous link immediately stops working.")
    public ResponseEntity<Invitations.InvitationManagement> rotateInvitation(@Parameter(hidden=true) TaskCaller caller,@RequestBody InvitationRotation input) {
        return result(invitations.update(caller,input.revision,null));
    }

    public record InvitationLookup(String token) {
        @Override public String toString() { return "InvitationLookup"; }
    }
    public record InvitationReview(Invitations.InvitationPreview invitation,String userId,String displayName,boolean existing) {}
    public record InvitationActivated(Invitations.InvitationReceipt receipt,boolean signedIn) {}
    public record InvitationRequestId(UUID requestId) {}

    @PostMapping("/projects/chat/invitations/preview")
    @Capability("")
    @Operation(summary="InvitationReview an invitation. Only the verified applicant sees their own identity.")
    public ResponseEntity<InvitationReview> previewInvitation(HttpServletRequest req,@RequestBody InvitationLookup input) {
        limits.invitationRequest(false);
        var plan=invitations.preview(input.token);
        if (req.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE)==null && req.getHeader("X-XA-Binding")==null)
            return result(new InvitationReview(plan,null,null,false));
        var applicant=login.applicant(req,input.token);
        return result(new InvitationReview(plan,applicant.userId(),applicant.displayName(),applicant.existing()));
    }

    @PostMapping("/projects/chat/invitations/activate")
    @Capability("")
    @Operation(summary="Confirm the reviewed revision as an existing user or with the verified invitation flow and X-XA-Binding")
    public ResponseEntity<InvitationActivated> activateInvitation(HttpServletRequest req,HttpServletResponse res,
                                               @RequestBody Invitations.InvitationActivation input) {
        limits.invitationRequest(true);
        var applicant=login.applicant(req,input.token());
        var receipt=invitations.activate(applicant,input);
        return result(new InvitationActivated(receipt,applicant.finish(res)));
    }

    @PostMapping("/projects/chat/invitations/status")
    @Capability("")
    @Operation(summary="Read my original invitation receipt after a lost response. Sign in first.")
    public ResponseEntity<Invitations.InvitationReceipt> invitationStatus(@Parameter(hidden=true) TaskCaller caller,@RequestBody InvitationRequestId input) {
        limits.invitationRequest(false);
        return result(invitations.status(caller,input.requestId));
    }
}
