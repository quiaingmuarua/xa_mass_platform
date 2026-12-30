package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.credits.WalletReconciliation;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;

@RestController
@Tag(name=ApiTags.USERS)
@RequestMapping("/api/v1/credits/reconciliation")
@ApiResponse(responseCode="200", description="Committed wallet evidence and coverage",useReturnTypeSchema=true)
@ApiResponse(responseCode="400", description="Invalid period, filter or cursor",content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="403", description="Platform wallet management required",content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="404", description="Unknown user",content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="503", description="Evidence temporarily unavailable",content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
public final class WalletReconciliationController {
    private final WalletReconciliation reports;
    private final UserDirectory users;
    public WalletReconciliationController(WalletReconciliation reports,UserDirectory users) {
        this.reports=reports;
        this.users=users;
    }

    private void require(TaskCaller caller,String user) {
        caller.requirePlatformManagement();
        caller.requirePermission("credits.manage");
        caller.requirePermission("credits.view");
        if (user!=null && !users.containsUser(PlatformWallet.userId(user)))
            throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND,"credits.reconciliation",null,null);
    }

    @GetMapping
    @Operation(summary="Reconcile shared wallets by posting date, inclusive, up to 62 days. Defaults to month to date.")
    public WalletReconciliation.Overview overview(@Parameter(hidden=true) TaskCaller caller,
            @RequestParam(required=false) LocalDate from,@RequestParam(required=false) LocalDate to,
            @RequestParam(defaultValue="all") String filter,@RequestParam(required=false) String userId,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") int limit) {
        require(caller,null);
        return reports.overview(caller.identityKey(),from,to,filter,userId,cursor,limit);
    }

    @GetMapping("/{userId}")
    @Operation(summary="Check daily balances against application evidence for a single wallet")
    public WalletReconciliation.Statement statement(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
            @RequestParam(required=false) LocalDate from,@RequestParam(required=false) LocalDate to) {
        require(caller,userId);
        return reports.statement(userId,from,to);
    }

    @GetMapping("/{userId}/receipts")
    @Operation(summary="Inspect original receipts for a posting day. Use source=finished to inspect by completion date.")
    public WalletReconciliation.Receipts receipts(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
            @RequestParam LocalDate day,@RequestParam(defaultValue="all") String source,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") int limit) {
        require(caller,userId);
        return reports.receipts(caller.identityKey(),userId,day,source,cursor,limit);
    }
}
