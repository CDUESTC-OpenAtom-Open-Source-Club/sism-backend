package com.sism.shared.infrastructure.year;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-10（年度开放兜底校验）：CycleYearResolver 反查单测。
 * JdbcTemplate mock 打桩，验证 id → 目标年的链路口径与「解析不到 → null」兜底。
 */
class CycleYearResolverTest {

    private JdbcTemplate jdbcTemplate;
    private CycleYearResolver resolver;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        resolver = new CycleYearResolver(jdbcTemplate);
    }

    @Test
    @DisplayName("resolveByCycleId：按 cycle.id 反查年度")
    void shouldResolveYearByCycleId() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(4L)))
                .thenReturn(List.of(2027));

        assertEquals(2027, resolver.resolveByCycleId(4L));
    }

    @Test
    @DisplayName("resolveByPlanId：plan → cycle 关联反查年度")
    void shouldResolveYearByPlanId() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(7L)))
                .thenReturn(List.of(2026));

        assertEquals(2026, resolver.resolveByPlanId(7L));
    }

    @Test
    @DisplayName("resolveByTaskId：task → plan(缺省回落 task 自身 cycle) → cycle 反查年度")
    void shouldResolveYearByTaskId() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(41003L)))
                .thenReturn(List.of(2027));

        assertEquals(2027, resolver.resolveByTaskId(41003L));
    }

    @Test
    @DisplayName("resolveByIndicatorId：indicator → task → plan → cycle 反查年度")
    void shouldResolveYearByIndicatorId() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(9001L)))
                .thenReturn(List.of(2026));

        assertEquals(2026, resolver.resolveByIndicatorId(9001L));
    }

    @Test
    @DisplayName("id 为 null → 直接返回 null，不打库")
    void shouldReturnNullWithoutQueryWhenIdIsNull() {
        assertNull(resolver.resolveByCycleId(null));
        assertNull(resolver.resolveByPlanId(null));
        assertNull(resolver.resolveByTaskId(null));
        assertNull(resolver.resolveByIndicatorId(null));
        verify(jdbcTemplate, never()).queryForList(anyString(), eq(Integer.class), eq(1L));
    }

    @Test
    @DisplayName("反查无行（草稿 / 断链）→ null（调用方按放行处理）")
    void shouldReturnNullWhenNoRowFound() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(99L)))
                .thenReturn(List.of());

        assertNull(resolver.resolveByCycleId(99L));
    }

    @Test
    @DisplayName("反查异常（元数据读取失败）→ null 放行兜底，不把写路径打挂")
    void shouldReturnNullWhenQueryFails() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(88L)))
                .thenThrow(new IllegalStateException("db hiccup"));

        assertNull(resolver.resolveByTaskId(88L));
    }
}
