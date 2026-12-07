package com.sism.iam.application.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 等保批次3a：密码策略单元测试。
 * 长度 8-20 + 大写字母/小写字母/数字/特殊字符四类至少三类，文案具体到缺哪类。
 */
@DisplayName("PasswordPolicy Tests")
class PasswordPolicyTest {

    @Test
    @DisplayName("Should accept password with all four categories")
    void shouldAcceptAllFourCategories() {
        PasswordPolicy.validateLength("Abcdef12!x");
        PasswordPolicy.validateLength("Aa1!Aa1!");
    }

    @Test
    @DisplayName("Should accept password with exactly three categories")
    void shouldAcceptThreeCategories() {
        // 大写 + 小写 + 数字
        PasswordPolicy.validateLength("Abcdef12");
        // 大写 + 数字 + 特殊
        PasswordPolicy.validateLength("ABCDEF12!");
        // 小写 + 数字 + 特殊
        PasswordPolicy.validateLength("abcdef12!");
        // 大写 + 小写 + 特殊
        PasswordPolicy.validateLength("Abcdefgh!");
    }

    @Test
    @DisplayName("Should reject password with only two categories and name missing ones")
    void shouldRejectTwoCategories() {
        // 小写 + 数字（缺大写、特殊）
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("abcdef12"));
        assertTrue(ex.getMessage().contains("大写字母"));
        assertTrue(ex.getMessage().contains("特殊字符"));

        // 字母 + 数字（大小写各算一类？不：小写+数字两类）——大小写字母混合但无数字无特殊
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("Abcdefgh"));
        assertTrue(ex2.getMessage().contains("数字"));
        assertTrue(ex2.getMessage().contains("特殊字符"));

        // 大写 + 特殊
        assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("ABCDEFG!"));
    }

    @Test
    @DisplayName("Should reject password with single category")
    void shouldRejectSingleCategory() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("abcdefgh"));
        assertTrue(ex.getMessage().contains("大写字母"));
        assertTrue(ex.getMessage().contains("数字"));
        assertTrue(ex.getMessage().contains("特殊字符"));
    }

    @Test
    @DisplayName("Should reject password outside length bounds")
    void shouldRejectBadLength() {
        // 7 位但四类齐全 → 长度不足
        IllegalArgumentException shortEx = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("Ab1!Ab1"));
        assertTrue(shortEx.getMessage().contains("长度必须为8-20"));

        // 21 位四类齐全 → 超长
        IllegalArgumentException longEx = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("Ab1!Ab1!Ab1!Ab1!Ab1!x"));
        assertTrue(longEx.getMessage().contains("长度必须为8-20"));
    }

    @Test
    @DisplayName("Should reject null and empty password")
    void shouldRejectNullAndEmpty() {
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.validateLength(null));
        assertThrows(IllegalArgumentException.class, () -> PasswordPolicy.validateLength(""));
    }

    @Test
    @DisplayName("Should reject when both length and categories fail, reporting both problems")
    void shouldRejectLengthAndCategoriesCombined() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> PasswordPolicy.validateLength("abc123"));
        assertTrue(ex.getMessage().contains("长度必须为8-20"));
        assertTrue(ex.getMessage().contains("缺少大写字母和特殊字符"));
    }

    @Test
    @DisplayName("missingCategories should list exactly what is missing")
    void missingCategoriesShouldReportPrecisely() {
        assertEquals(List.of(), PasswordPolicy.missingCategories("Ab1!aaaa"));
        assertEquals(List.of("大写字母", "特殊字符"), PasswordPolicy.missingCategories("abc12345"));
        assertEquals(List.of("数字", "特殊字符"), PasswordPolicy.missingCategories("Abcdefgh"));
    }

    @Test
    @DisplayName("Chinese full-width characters count as special characters")
    void fullWidthCharactersCountAsSpecial() {
        // 全角字符不是字母也不是数字 → 按特殊字符类计
        PasswordPolicy.validateLength("Abcdef12！＠");
    }
}
