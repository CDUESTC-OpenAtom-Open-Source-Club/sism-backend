package com.sism.strategy.interfaces.rest;

import com.sism.common.ApiResponse;
import com.sism.shared.application.dto.CurrentUser;
import com.sism.strategy.application.PlanApplicationService;
import com.sism.strategy.application.StrategyApplicationService;
import com.sism.strategy.interfaces.dto.CreatePlanRequest;
import com.sism.strategy.interfaces.dto.PlanResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-10（年度开放兜底校验）：创建规划入口的年度门禁单测。
 * CycleYearResolver 用真实实例打在 mocked JdbcTemplate 上（目标年由用例控制），
 * YearOpenGuard 走真实判定。
 */
class PlanControllerTest {

    private PlanApplicationService planApplicationService;
    private StrategyApplicationService strategyApplicationService;
    private JdbcTemplate jdbcTemplate;
    private PlanController controller;

    @BeforeEach
    void setUp() {
        planApplicationService = mock(PlanApplicationService.class);
        strategyApplicationService = mock(StrategyApplicationService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        controller = new PlanController(
                planApplicationService,
                strategyApplicationService,
                new com.sism.shared.infrastructure.year.CycleYearResolver(jdbcTemplate));
    }

    /** 当前自然年 / 下一年由系统日期推导，测试不依赖运行时刻 */
    private static int currentYear() {
        return java.time.LocalDate.now().getYear();
    }

    private CurrentUser userWithRoles(String... roleCodes) {
        return new CurrentUser(
                9L, "tester", "Tester", null, 59L,
                java.util.Arrays.stream(roleCodes)
                        .map(SimpleGrantedAuthority::new)
                        .collect(Collectors.toList()));
    }

    private CreatePlanRequest createPlanRequest(Long cycleId) {
        CreatePlanRequest request = new CreatePlanRequest();
        request.setPlanName("年度规划");
        request.setCycleId(cycleId);
        request.setPlanType("STRATEGY");
        return request;
    }

    private void stubCycleYear(Long cycleId, Integer year) {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(cycleId)))
                .thenReturn(year == null ? List.of() : List.of(year));
    }

    @Test
    @DisplayName("年度兜底：非战略部账号创建未来年规划 → 409 拒绝，不进入创建链路")
    void shouldRejectCreatePlanOfFutureYearForNonStrategyDeptUser() {
        stubCycleYear(4L, currentYear() + 1);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> controller.createPlan(createPlanRequest(4L), userWithRoles("ROLE_REPORTER")));

        verify(planApplicationService, never()).createPlan(any());
    }

    @Test
    @DisplayName("年度兜底：战略发展部账号创建未来年规划 → 放行")
    void shouldAllowCreatePlanOfFutureYearForStrategyDeptHead() {
        stubCycleYear(4L, currentYear() + 1);
        when(planApplicationService.createPlan(any())).thenReturn(mock(PlanResponse.class));

        ResponseEntity<ApiResponse<PlanResponse>> response =
                controller.createPlan(createPlanRequest(4L), userWithRoles("ROLE_STRATEGY_DEPT_HEAD"));

        assertEquals(200, response.getStatusCode().value());
        verify(planApplicationService).createPlan(any());
    }

    @Test
    @DisplayName("年度兜底：非战略部账号创建当年规划 → 放行")
    void shouldAllowCreatePlanOfCurrentYearForNonStrategyDeptUser() {
        stubCycleYear(4L, currentYear());
        when(planApplicationService.createPlan(any())).thenReturn(mock(PlanResponse.class));

        ResponseEntity<ApiResponse<PlanResponse>> response =
                controller.createPlan(createPlanRequest(4L), userWithRoles("ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(planApplicationService).createPlan(any());
    }

    @Test
    @DisplayName("年度兜底：cycleId 解析不到年份 → 放行")
    void shouldAllowCreatePlanWhenTargetYearUnresolvable() {
        // 不 stub queryForList → mock 返回 null → resolver 兜底 null → 放行
        when(planApplicationService.createPlan(any())).thenReturn(mock(PlanResponse.class));

        ResponseEntity<ApiResponse<PlanResponse>> response =
                controller.createPlan(createPlanRequest(4L), userWithRoles("ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(planApplicationService).createPlan(any());
    }
}
