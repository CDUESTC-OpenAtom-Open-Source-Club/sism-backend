package com.sism.shared.infrastructure.year;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 2026-12-10（年度开放权限后端兜底）：目标年度解析。
 *
 * <p>写端点的入参形态不统一：有的直接给 {@code cycleId}，有的只给 {@code taskId} /
 * {@code planId} / 实体 id。本解析器把「这些 id 指向哪个考核年度」统一收口为一条
 * 只读反查（cycle ← plan ← sys_task ← indicator），供
 * {@link com.sism.shared.domain.year.YearOpenGuard} 判定。
 *
 * <p>解析不到（id 为空、行不存在、关联链断开）一律返回 {@code null}，
 * 由调用方按「无法判定 → 放行」处理：年度门禁的职责是拦未来年，不是替代既有的
 * 数据完整性校验；把脏数据/历史数据在这里拦成 409 会让无关业务一起坏掉。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CycleYearResolver {

    private static final String SQL_BY_CYCLE =
            "SELECT c.year FROM public.cycle c WHERE c.id = ?";

    private static final String SQL_BY_PLAN =
            "SELECT c.year FROM public.plan p JOIN public.cycle c ON c.id = p.cycle_id WHERE p.id = ?";

    /**
     * 任务的年度口径：以所属计划的 cycle 为准，计划缺失时回落到任务自身的 cycle_id
     * （sys_task.cycle_id 非空且创建/更新时已校验与计划一致）。
     */
    private static final String SQL_BY_TASK = """
            SELECT c.year
            FROM public.sys_task t
            LEFT JOIN public.plan p ON p.id = t.plan_id
            JOIN public.cycle c ON c.id = COALESCE(p.cycle_id, t.cycle_id)
            WHERE t.task_id = ?
            """;

    /** 指标的年度口径：indicator → sys_task → plan → cycle（与列表接口的 year 口径同源）。 */
    private static final String SQL_BY_INDICATOR = """
            SELECT c.year
            FROM public.indicator i
            LEFT JOIN public.sys_task t ON t.task_id = i.task_id
            LEFT JOIN public.plan p ON p.id = t.plan_id
            JOIN public.cycle c ON c.id = COALESCE(p.cycle_id, t.cycle_id)
            WHERE i.id = ?
            """;

    private final JdbcTemplate jdbcTemplate;

    public Integer resolveByCycleId(Long cycleId) {
        return firstYear(SQL_BY_CYCLE, cycleId);
    }

    public Integer resolveByPlanId(Long planId) {
        return firstYear(SQL_BY_PLAN, planId);
    }

    public Integer resolveByTaskId(Long taskId) {
        return firstYear(SQL_BY_TASK, taskId);
    }

    public Integer resolveByIndicatorId(Long indicatorId) {
        return firstYear(SQL_BY_INDICATOR, indicatorId);
    }

    private Integer firstYear(String sql, Long id) {
        if (id == null) {
            return null;
        }
        try {
            List<Integer> years = jdbcTemplate.queryForList(sql, Integer.class, id);
            return years == null || years.isEmpty() ? null : years.get(0);
        } catch (RuntimeException ex) {
            // 反查失败不阻断写路径：年度门禁是兜底防线，不能因元数据读取异常把正常业务打挂
            log.warn("[YearOpenGuard] 年度反查失败，按无法判定放行: id={}, err={}", id, ex.getMessage());
            return null;
        }
    }
}
