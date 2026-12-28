package com.xa.mass.server.api.v1.controller;

import com.xa.mass.server.credits.CreditModels;
import com.xa.mass.server.credits.UsdCredits;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/credits/accounts/{userId}")
public final class UsdCreditController {
    private final UsdCredits accounts;
    private final UserDirectory users;
    public UsdCreditController(UsdCredits accounts, UserDirectory users) {
        this.accounts=accounts;
        this.users=users;
    }
    private String target(TaskCaller caller,String id,boolean write) {
        caller.requirePermission(write ? "credits.manage" : "credits.view");
        if (write || !id.equals(caller.userId())) {
            caller.requirePlatformManagement();
            caller.requirePermission("credits.manage");
        }
        if (!users.containsUser(CreditModels.userId(id)))
            throw new ServerException(ServerErrorCode.CREDIT_ACCOUNT_NOT_FOUND,"credits.account",null,null);
        return id;
    }

    @GetMapping
    @Operation(summary="Read available, settled and pending USD credits")
    public UsdCredits.Balance read(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId) {
        return accounts.balance(target(caller,userId,false));
    }

    @GetMapping("/adjustments")
    @Operation(summary="Read manual USD adjustments, most recent first")
    public UsdCredits.History history(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
            @RequestParam(required=false) String cursor,@RequestParam(defaultValue="50") int limit) {
        return accounts.history(target(caller,userId,false),cursor,limit);
    }

    @PostMapping("/adjustments")
    @Operation(summary="Apply a USD adjustment once by requestId. A rejected correction retains its original result.")
    public UsdCredits.Receipt adjust(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
                                     @RequestBody UsdCredits.Adjustment input) {
        return accounts.adjust(target(caller,userId,true),caller.userId(),input);
    }

    @GetMapping("/adjustments/{requestId}")
    @Operation(summary="Look up the immutable USD adjustment receipt. Absence does not prove rollback.")
    public UsdCredits.Receipt receipt(@Parameter(hidden=true) TaskCaller caller,@PathVariable String userId,
                                      @PathVariable String requestId) {
        return accounts.find(target(caller,userId,false),requestId);
    }
}
