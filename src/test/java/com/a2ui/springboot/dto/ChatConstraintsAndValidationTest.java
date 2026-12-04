package com.a2ui.springboot.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.dto.SendChatMessageRequest;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ChatConstraintsAndValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void closeValidator() {
        if (factory != null) {
            factory.close();
        }
    }

    @Test
    void acceptsBoundaryLengthsForTitleAndContent() {
        assertThat(validator.validate(new CreateChatSessionRequest("a".repeat(ChatConstraints.MAX_TITLE_LENGTH))))
                .isEmpty();
        assertThat(validator.validate(new SendChatMessageRequest("b".repeat(ChatConstraints.MAX_CONTENT_LENGTH))))
                .isEmpty();
    }

    @Test
    void rejectsOversizedBlankAndControlCharacters() {
        assertThat(validator.validate(new CreateChatSessionRequest("   "))).isNotEmpty();
        assertThat(validator.validate(new CreateChatSessionRequest("a".repeat(ChatConstraints.MAX_TITLE_LENGTH + 1))))
                .isNotEmpty();
        assertThat(validator.validate(new CreateChatSessionRequest("bad\ntitle"))).isNotEmpty();

        assertThat(validator.validate(new SendChatMessageRequest(null))).isNotEmpty();
        assertThat(validator.validate(new SendChatMessageRequest("   "))).isNotEmpty();
        assertThat(validator.validate(new SendChatMessageRequest("b".repeat(ChatConstraints.MAX_CONTENT_LENGTH + 1))))
                .isNotEmpty();
        assertThat(validator.validate(new SendChatMessageRequest("bad\u0000char"))).isNotEmpty();
    }
}
