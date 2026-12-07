package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.UUID;

public record SessionResponse(UUID id, String title, Instant createdAt) {
}
