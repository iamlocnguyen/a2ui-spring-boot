package com.a2ui.springboot.service;

import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Per-request immutable execution budget preventing infinite LLM loops and enforcing total deadlines.
 */
final class GenerationBudget {

    static final int MAX_LLM_CALLS = 3;
    static final int MAX_FETCH_ROUNDS = 1;
    static final int MAX_QUERIES = 3;
    private static final Duration MIN_REMAINING_FOR_LLM = Duration.ofSeconds(2);

    private final Clock clock;
    private final Instant deadline;
    private int llmCalls;
    private int fetchRounds;
    private int repairs;

    GenerationBudget(Clock clock, Duration totalBudget) {
        this.clock = clock;
        Duration effective = (totalBudget == null || totalBudget.isNegative() || totalBudget.isZero())
                ? Duration.ofSeconds(45)
                : totalBudget;
        this.deadline = clock.instant().plus(effective);
    }

    Duration nextCallTimeout(Duration perCallCap) {
        Duration remaining = Duration.between(clock.instant(), deadline);
        if (remaining.isNegative() || remaining.compareTo(MIN_REMAINING_FOR_LLM) < 0) {
            throw new LlmException(ErrorCode.TIMEOUT, "LLM generation exceeded total time budget");
        }
        if (perCallCap == null || perCallCap.isNegative() || perCallCap.isZero()) {
            return remaining;
        }
        return remaining.compareTo(perCallCap) < 0 ? remaining : perCallCap;
    }

    void beforeLlmCall() {
        if (++llmCalls > MAX_LLM_CALLS) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM exceeded max step budget");
        }
    }

    void beforeFetch() {
        if (++fetchRounds > MAX_FETCH_ROUNDS) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "Exceeded max data-fetch rounds");
        }
    }

    boolean tryConsumeRepair() {
        return repairs++ == 0;
    }

    int llmCallsUsed() {
        return llmCalls;
    }

    int fetchRoundsUsed() {
        return fetchRounds;
    }

    int repairsUsed() {
        return repairs;
    }
}
