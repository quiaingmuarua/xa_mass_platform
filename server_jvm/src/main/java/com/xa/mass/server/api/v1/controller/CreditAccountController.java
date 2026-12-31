package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.credits.PlatformWallet;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.web.bind.annotation.*;

@RestController
@Tag(name=ApiTags.USERS)
@ApiResponse(responseCode="200", description="Confirmed point account response", useReturnTypeSchema=true)
@ApiResponse(responseCode="400", description="Invalid adjustment or cursor", content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="403", description="Account access denied", content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="404", description="Unknown user or adjustment", content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@ApiResponse(responseCode="503", description="Reconcile the original requestId before retrying", content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
@RequestMapping("/api/v1/credits/accounts/{userId}")
public final class CreditAccountController {
    private final PlatformWallet accounts;
    private final UserDirectory users;
    public CreditAccountController(PlatformWallet accounts, UserDirectory users) {
        this.accounts=accounts;
        this.users=users;
    }
    private String target(TaskCaller caller,String id,boolean write) {
        caller.requirePermission(write ? "credits.manage" : "credits.view");
        if (write || !id.equals(caller.userId())) {
            caller.requirePlatformManagement();
            caller.requirePermission("credits.manage");
        }
        if (!users.containsUser(PlatformWallet.userId(id)))
            throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND,"credits.account",null,null);
        return id;
    }

    @GetMapping
    @Operation(summary="Read available, settled and pending points")
    public PlatformWallet.Balance read(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId) {
        return accounts.balance(target(caller,userId,false));
    }

    @GetMapping("/adjustments")
    @Operation(summary="Read manual point adjustments, most recent first")
    public PlatformWallet.History history(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") int limit) {
        return accounts.history(target(caller,userId,false),cursor,limit);
    }

    @PostMapping("/adjustments")
    @ApiResponse(responseCode="409", description="Adjustment identity conflict", content=@Content(schema=@Schema(implementation=ApiErrorResponse.class)))
    @Operation(summary="Apply a point adjustment once by requestId. A rejected correction retains its original result.")
    public PlatformWallet.Receipt adjust(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
                                     @RequestBody PlatformWallet.Adjustment input) {
        return accounts.adjust(target(caller,userId,true),caller.userId(),input);
    }

    @GetMapping("/adjustments/{requestId}")
    @Operation(summary="Look up the immutable point adjustment receipt. Absence does not prove rollback.")
    public PlatformWallet.Receipt receipt(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
                                      @PathVariable String requestId) {
        return accounts.find(target(caller,userId,false),requestId);
    }
}
