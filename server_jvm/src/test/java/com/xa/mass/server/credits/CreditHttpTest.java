package com.xa.mass.server.credits;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.CreditAccountController;
import com.xa.mass.server.api.v1.controller.UserController;
import com.xa.mass.server.credits.LegacyPointModels.*;
import com.xa.mass.server.error.*;
import com.xa.mass.server.project.*;
import com.xa.mass.server.user.UserDirectory;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CreditHttpTest {
    final WalletReconciliation reports=mock(WalletReconciliation.class);
    final PlatformWallet store = mock(PlatformWallet.class);
    UserDirectory users;
    MockMvc http;
    final String path = "/api/v1/credits/accounts/1001";
    @TempDir java.nio.file.Path temp;
    UserDirectory directory() { return directory(temp); }
    static UserDirectory directory(java.nio.file.Path temp) {
        return com.xa.mass.server.testing.TaskCallers.writableDevelopmentDirectory(temp, new ProjectDirectory(new ProjectAssemblyProperties(List.of(
                ProjectDefinition.targeted("messages", List.of("g"), null),
                ProjectDefinition.targeted("batch-checks", List.of("g"), null))), List.of()));
    }
    @BeforeEach void start() {
        users = directory();
        http = MockMvcBuilders.standaloneSetup(new CreditAccountController(store,users), new UserController(users),
                new com.xa.mass.server.api.v1.controller.WalletReconciliationController(reports,users))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(users, JsonMapper.builder().build())).build();
    }
    @AfterEach void stop() throws Exception { users.close(); }
    @Test void reportPrivilegesAreCheckedBeforeUserLookupEvenForOwnReceipts() throws Exception {
        var base="/api/v1/credits/reconciliation";
        for (String suffix: List.of("","/1001","/1001/receipts?day=2026-12-30","/nobody")) {
            http.perform(get(base+suffix)).andExpect(status().isUnauthorized());
            http.perform(get(base+suffix).header("Authorization","Bearer xak_dev_1001")).andExpect(status().isForbidden());
        }
        verifyNoInteractions(reports);
        http.perform(get(base).header("Authorization","Bearer xak_dev_1000")).andExpect(status().isOk());
        verify(reports).overview("user:1000",null,null,"all",null,null,50);
        http.perform(get(base+"/nobody").header("Authorization","Bearer xak_dev_1000")).andExpect(status().isNotFound());
    }

    @Test void savedReportLinksCannotBypassScopeOrRevocation() throws Exception {
        var admin=users.authenticate("xak_dev_1000");
        var base="/api/v1/credits/reconciliation";
        users.create(admin,new UserDirectory.User("vendor","Vendor","supplier",List.of()));
        users.create(admin,new UserDirectory.User("local","Local","admin",List.of("messages","batch-checks")));
        users.create(admin,new UserDirectory.User("owner","Owner","admin",List.of(),List.of(),true));
        for (String user: List.of("vendor","local")) {
            var key=users.issueAccessKey(admin,user).accessKey();
            for (String path:List.of(base,base+"/1001",base+"/1001/receipts?day=2026-12-30"))
                http.perform(get(path).header("Authorization","Bearer "+key)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(reports);
        var old=users.issueAccessKey(admin,"owner").accessKey();
        http.perform(get(base).header("Authorization","Bearer "+old)).andExpect(status().isOk());
        users.setEnabled(admin,"owner",false);
        http.perform(get(base+"?cursor=stale").header("Authorization","Bearer "+old)).andExpect(status().isUnauthorized());
        http.perform(get(base+"/1001").header("Authorization","Bearer "+old)).andExpect(status().isUnauthorized());
        verify(reports,only()).overview("user:owner",null,null,"all",null,null,50);
    }

    @Test void selfReadAndManagementAreSeparate() throws Exception {
        http.perform(get(path)).andExpect(status().isUnauthorized());
        http.perform(get(path).header("Authorization","Bearer xak_dev_1002")).andExpect(status().isForbidden());
        http.perform(get(path).header("Authorization","Bearer xak_dev_unknown")).andExpect(status().isUnauthorized());
        http.perform(post(path+"/adjustments").header("Authorization","Bearer xak_dev_1001")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        verifyNoInteractions(store);
        when(store.balance("1001")).thenReturn(new PlatformWallet.Balance("POINTS","0","0","0","0","0",false));
        http.perform(get(path).header("Authorization","Bearer xak_dev_1001")).andExpect(status().isOk());
        http.perform(get(path).header("Authorization","Bearer xak_dev_1000")).andExpect(status().isOk());
        http.perform(get("/api/v1/users/1001/credits").header("Authorization","Bearer xak_dev_1000")).andExpect(status().isNotFound());
    }
}
