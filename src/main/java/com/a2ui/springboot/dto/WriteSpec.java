package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Parameterized server-owned DML write template proposed in Grounded Step 1")
public record WriteSpec(
        String id,
        String sql
) {
}
