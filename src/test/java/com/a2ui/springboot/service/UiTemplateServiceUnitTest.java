package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class UiTemplateServiceUnitTest {

    @Test
    void sanitizesValidNamesAndStripsControlAndBidiChars() {
        assertThat(UiTemplateService.sanitizeName("  Quản lý   đơn hàng  ")).isEqualTo("Quản lý đơn hàng");
        assertThat(UiTemplateService.sanitizeName("Form\u202E\tTest\n1")).isEqualTo("Form Test 1");
        assertThat(UiTemplateService.sanitizeName("a".repeat(UiTemplateService.MAX_NAME_LENGTH)))
                .hasSize(UiTemplateService.MAX_NAME_LENGTH);
        assertThat(UiTemplateService.normalizeName("Quản Lý Đơn")).isEqualTo("quản lý đơn");
    }

    @Test
    void rejectsNullBlankControlOnlyNullByteAndOversizedNames() {
        assertThatThrownBy(() -> UiTemplateService.sanitizeName(null))
                .isInstanceOf(InvalidTemplateException.class);
        assertThatThrownBy(() -> UiTemplateService.sanitizeName("   \t\n "))
                .isInstanceOf(InvalidTemplateException.class);
        assertThatThrownBy(() -> UiTemplateService.sanitizeName("\u202E\u200B"))
                .isInstanceOf(InvalidTemplateException.class);
        assertThatThrownBy(() -> UiTemplateService.sanitizeName("abc\u0000def"))
                .isInstanceOf(InvalidTemplateException.class);
        assertThatThrownBy(() -> UiTemplateService.sanitizeName("a".repeat(UiTemplateService.MAX_NAME_LENGTH + 1)))
                .isInstanceOf(InvalidTemplateException.class);
    }
}
