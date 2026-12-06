package com.a2ui.springboot.controller;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.a2ui.springboot.service.UserDatabaseRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(A2uiDatabaseController.class)
class A2uiDatabaseControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UserDatabaseRegistry registry;

    @Test
    void listsConfiguredDatabasesSafely() throws Exception {
        when(registry.listDatabases()).thenReturn(List.of(
                new DatabaseInfoResponse("dev", "Default (System Dev)", "Primary a2ui_dev database", "", true),
                new DatabaseInfoResponse("retail", "User 1 · Retail", "retail_orders", "retail_orders", true)
        ));

        mockMvc.perform(get("/api/a2ui/databases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].key").value("dev"))
                .andExpect(jsonPath("$[1].key").value("retail"))
                .andExpect(jsonPath("$[1].tableName").value("retail_orders"))
                .andExpect(jsonPath("$[1].available").value(true))
                .andExpect(jsonPath("$[1].url").doesNotExist())
                .andExpect(jsonPath("$[1].password").doesNotExist());
    }
}
