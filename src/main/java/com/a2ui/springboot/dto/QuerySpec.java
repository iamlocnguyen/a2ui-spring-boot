package com.a2ui.springboot.dto;

/**
 * Validated query reference requested by the LLM in Step 1 of grounded UI generation.
 */
public record QuerySpec(String id, String sql) {
}
