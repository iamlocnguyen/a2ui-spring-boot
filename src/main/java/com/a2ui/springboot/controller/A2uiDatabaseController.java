package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.a2ui.springboot.service.UserDatabaseRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/a2ui/databases")
@Tag(name = "A2UI Databases", description = "Inspect available user databases for multi-DB schema grounding and SQL testing")
public class A2uiDatabaseController extends ChatApiController {

    private final UserDatabaseRegistry registry;

    public A2uiDatabaseController(UserDatabaseRegistry registry) {
        this.registry = registry;
    }

    @GetMapping
    @Operation(summary = "List configured user databases (safe metadata only)")
    @ApiResponse(responseCode = "200", description = "List of database profiles")
    public List<DatabaseInfoResponse> listDatabases() {
        return registry.listDatabases();
    }
}
