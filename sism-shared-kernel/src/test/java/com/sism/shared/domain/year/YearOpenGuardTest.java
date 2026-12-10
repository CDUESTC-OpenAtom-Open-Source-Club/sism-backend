package com.sism.shared.domain.year;

import com.sism.exception.BusinessConflictException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-10（年度开放兜底校验）：YearOpenGuard 纯判定单测。
 * 当前年显式传入以固定边界（2026 为基准年），不依赖系统时钟。
 */
class YearOpenGuardTest {

    private static final int CURRENT_YEAR = 2026;

    private static Collection<String> roles(String... codes) {
        return List.of(codes);
    }

    @Test
    @DisplayName("目标年解析不到（null）→ 放行（不过度拦截的兜底）")
    void shouldPassWhenTargetYearIsNull() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(null, roles("ROLE_REPORTER"), CURRENT_YEAR));
        assertTrue(YearOpenGuard.isYearOpen(null, roles(), CURRENT_YEAR));
    }

    @Test
    @DisplayName("目标年 = 当前年 → 任意角色放行")
    void shouldPassCurrentYearForAnyRole() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(2026, roles("ROLE_REPORTER"), CURRENT_YEAR));
        assertTrue(YearOpenGuard.isYearOpen(2026, List.of(), CURRENT_YEAR));
    }

    @Test
    @DisplayName("目标年 < 当前年（历史数据）→ 放行")
    void shouldPassPastYearForAnyRole() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(2024, roles("ROLE_REPORTER"), CURRENT_YEAR));
    }

    @Test
    @DisplayName("未来年 + 非战略部角色 → 拒绝，异常文案带目标年与当前年")
    void shouldRejectFutureYearForNonStrategyRole() {
        BusinessConflictException ex = assertThrows(
                BusinessConflictException.class,
                () -> YearOpenGuard.assertYearOpen(2027, roles("ROLE_REPORTER"), CURRENT_YEAR));
        assertTrue(ex.getMessage().contains("2027"));
        assertTrue(ex.getMessage().contains("2026"));
    }

    @Test
    @DisplayName("未来年 + 无任何角色 → 拒绝")
    void shouldRejectFutureYearForAnonymousRoles() {
        assertThrows(BusinessConflictException.class,
                () -> YearOpenGuard.assertYearOpen(2027, List.of(), CURRENT_YEAR));
        assertThrows(BusinessConflictException.class,
                () -> YearOpenGuard.assertYearOpen(2027, null, CURRENT_YEAR));
    }

    @Test
    @DisplayName("未来年 + 战略发展部负责人（ROLE_ 前缀形态）→ 放行")
    void shouldAllowFutureYearForStrategyDeptHead() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(
                2027, roles("ROLE_STRATEGY_DEPT_HEAD"), CURRENT_YEAR));
    }

    @Test
    @DisplayName("未来年 + 分管校领导 → 放行")
    void shouldAllowFutureYearForVicePresident() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(
                2027, roles("ROLE_VICE_PRESIDENT"), CURRENT_YEAR));
    }

    @Test
    @DisplayName("未来年 + 库内无前缀角色形态（STRATEGY_DEPT_HEAD）→ 放行（归一化兼容）")
    void shouldAllowFutureYearForUnprefixedRoleCode() {
        assertDoesNotThrow(() -> YearOpenGuard.assertYearOpen(
                2027, roles("STRATEGY_DEPT_HEAD"), CURRENT_YEAR));
    }

    @Test
    @DisplayName("未来年 + 持有无关角色（如超管组织 ROLE_USER）→ 拒绝")
    void shouldRejectFutureYearForUnrelatedRole() {
        assertThrows(BusinessConflictException.class,
                () -> YearOpenGuard.assertYearOpen(2027, roles("ROLE_USER"), CURRENT_YEAR));
    }

    @Test
    @DisplayName("roleCodes(CurrentUser)：null 用户 → 空集合；authorities 原样透传")
    void shouldCollectRoleCodesFromAuthorities() {
        assertTrue(YearOpenGuard.roleCodes((com.sism.shared.application.dto.CurrentUser) null).isEmpty());

        com.sism.shared.application.dto.CurrentUser user = new com.sism.shared.application.dto.CurrentUser(
                1L, "u", "u", null, 35L,
                List.of(new SimpleGrantedAuthority("ROLE_STRATEGY_DEPT_HEAD")));
        assertEquals(List.of("ROLE_STRATEGY_DEPT_HEAD"), YearOpenGuard.roleCodes(user));

        assertTrue(YearOpenGuard.roleCodes((Collection<? extends org.springframework.security.core.GrantedAuthority>) null).isEmpty());
    }

    @Test
    @DisplayName("hasStrategyYearWriteRole：空集合 → false")
    void shouldReturnFalseForEmptyRoles() {
        assertFalse(YearOpenGuard.hasStrategyYearWriteRole(List.of()));
        assertFalse(YearOpenGuard.hasStrategyYearWriteRole(null));
    }
}
