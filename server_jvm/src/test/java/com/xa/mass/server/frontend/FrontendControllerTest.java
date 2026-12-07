package com.xa.mass.server.frontend;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FrontendControllerTest {

    @Test
    void forwardsFrontendRoutesToTheVueEntryPoint() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                new FrontendController()
        ).build();

        for (String path : new String[]{
                "/",
                "/runtime/projects",
                "/runtime/projects/",
                "/runtime/workers",
                "/runtime/workers/",
                "/runtime/tasks",
                "/runtime/tasks/",
                "/storage/tasks",
                "/storage/tasks/",
                "/api-reference",
                "/api-reference/",
                "/reference/error-codes",
                "/reference/error-codes/"
        }) {
            mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(forwardedUrl("/index.html"));
        }
    }

    @Test
    void forwardsRuntimeTaskQueriesWithoutCatchingUnknownApiOrAssetPaths() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new FrontendController()).build();
        mockMvc.perform(get("/runtime/tasks?tab=finite&view=create"))
                .andExpect(status().isOk()).andExpect(forwardedUrl("/index.html"));
        mockMvc.perform(get("/storage/tasks?project=retired&historyId=saved"))
                .andExpect(status().isOk()).andExpect(forwardedUrl("/index.html"));
        for (String path : new String[]{"/api/v1/unknown", "/static/unknown.js", "/task-workbench", "/runtime/tasks/unknown"}) {
            mockMvc.perform(get(path)).andExpect(status().isNotFound());
        }
    }
}
