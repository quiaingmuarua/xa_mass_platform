package com.xa.mass.server.credits;

import com.xa.mass.server.api.AccessKeyFilter;
import com.xa.mass.server.api.ApiExceptionHandler;
import com.xa.mass.server.api.TaskCallerHttpConfiguration;
import com.xa.mass.server.api.v1.controller.UsdCreditController;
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
        http = MockMvcBuilders.standaloneSetup(new UsdCreditController(store,users), new UserController(users))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(TaskCallerHttpConfiguration.resolver())
                .addFilters(new AccessKeyFilter(users, JsonMapper.builder().build())).build();
    }
    @AfterEach void stop() throws Exception { users.close(); }
    @Test void selfReadAndManagementAreSeparate() throws Exception {
        http.perform(get(path)).andExpect(status().isUnauthorized());
        http.perform(get(path).header("Authorization","Bearer xak_dev_1002")).andExpect(status().isForbidden());
        http.perform(get(path).header("Authorization","Bearer xak_dev_unknown")).andExpect(status().isUnauthorized());
        http.perform(post(path+"/adjustments").header("Authorization","Bearer xak_dev_1001")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        verifyNoInteractions(store);
        when(store.balance("1001")).thenReturn(new PlatformWallet.Balance("USD","0","0","0","0",false));
        http.perform(get(path).header("Authorization","Bearer xak_dev_1001")).andExpect(status().isOk());
        http.perform(get(path).header("Authorization","Bearer xak_dev_1000")).andExpect(status().isOk());
        http.perform(get("/api/v1/users/1001/credits").header("Authorization","Bearer xak_dev_1000")).andExpect(status().isNotFound());
    }
}
