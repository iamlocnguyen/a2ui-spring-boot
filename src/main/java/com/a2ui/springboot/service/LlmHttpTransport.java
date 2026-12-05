package com.a2ui.springboot.service;

import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared bounded JDK HttpClient transport and JSON extraction utilities for LLM providers.
 */
final class LlmHttpTransport {

    private static final int MAX_RESPONSE_BYTES = 256 * 1024;

    private LlmHttpTransport() {
    }

    static String sendAndReadBody(
            HttpClient httpClient,
            HttpRequest request,
            Duration effectiveTimeout,
            Logger log
    ) {
        CompletableFuture<HttpResponse<InputStream>> future = httpClient.sendAsync(
                request,
                HttpResponse.BodyHandlers.ofInputStream()
        );
        try {
            HttpResponse<InputStream> response = future
                    .orTimeout(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .get();

            int status = response.statusCode();
            if (status == 429) {
                Integer retryAfter = parseRetryAfter(response);
                drainQuietly(response.body());
                throw new LlmException(ErrorCode.RATE_LIMITED, "LLM rate limited", retryAfter, null);
            }
            if (status == 401 || status == 403) {
                drainQuietly(response.body());
                log.error("LLM upstream authentication error status={}", status);
                throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable");
            }
            if (status < 200 || status >= 300) {
                drainQuietly(response.body());
                log.warn("LLM upstream error status={}", status);
                throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable");
            }
            return readBounded(response.body());
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof TimeoutException) {
                future.cancel(true);
                throw new LlmException(ErrorCode.TIMEOUT, "LLM request timed out", null, cause);
            }
            if (cause instanceof LlmException llmEx) {
                throw llmEx;
            }
            log.warn("LLM transport error: {}", cause != null ? cause.getClass().getSimpleName() : "unknown");
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable", null, cause);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM request interrupted", null, ex);
        } catch (IOException ex) {
            log.warn("LLM response read error: {}", ex.getClass().getSimpleName());
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable", null, ex);
        }
    }

    static JsonNode parseJsonContent(ObjectMapper mapper, String rawText) {
        String stripped = stripSingleMarkdownFence(rawText.trim());
        try {
            return mapper.readTree(stripped);
        } catch (JacksonException firstEx) {
            String extracted = extractFirstJsonObject(stripped);
            if (extracted != null) {
                try {
                    return mapper.readTree(extracted);
                } catch (JacksonException ignored) {
                }
            }
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM returned malformed JSON", null, firstEx);
        }
    }

    static String stripSingleMarkdownFence(String text) {
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return text.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return text;
    }

    private static String extractFirstJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (!inString) {
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return text.substring(start, i + 1);
                    }
                }
            }
        }
        return null;
    }

    static String trimTrailingSlashes(String raw) {
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String readBounded(InputStream is) throws IOException {
        try (is) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = is.read(buf)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM response exceeded byte limit");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void drainQuietly(InputStream is) {
        if (is != null) {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Integer parseRetryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After")
                .flatMap(val -> {
                    try {
                        int seconds = Integer.parseInt(val.trim());
                        return Optional.of(Math.min(Math.max(seconds, 1), 120));
                    } catch (NumberFormatException ex) {
                        return Optional.empty();
                    }
                })
                .orElse(null);
    }
}
