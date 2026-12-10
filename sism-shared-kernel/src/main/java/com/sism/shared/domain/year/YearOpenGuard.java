package com.sism.shared.domain.year;

import com.sism.exception.BusinessConflictException;
import com.sism.shared.application.dto.CurrentUser;
import org.springframework.security.core.GrantedAuthority;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 2026-12-10（年度开放权限后端兜底）：目标年度是否允许当前账号操作。
 *
 * <p>口径与已上线的前端门禁（{@code frontend/src/5-shared/lib/timeContext.ts}：
 * 非战略发展部账号的年份选择器过滤掉未来年、{@code isReadOnly} 覆盖未来年）保持一致：
 * <ul>
 *   <li>目标年 {@code <=} 当前自然年 → 放行；</li>
 *   <li>目标年 {@code >} 当前自然年 → 仅战略发展部角色放行
 *       （{@code ROLE_STRATEGY_DEPT_HEAD} / {@code ROLE_VICE_PRESIDENT}，
 *       与 {@code CycleController.CYCLE_WRITE_ACCESS} 同口径）；</li>
 *   <li>目标年无法解析（null，如既无 cycle 也无 task 关联的草稿）→ 放行。
 *       这是「不过度拦截」的兜底：拿不到年份就无从判定，宁可交给既有业务守卫，
 *       也不能把历史数据或内部落库路径一并打挂。</li>
 * </ul>
 *
 * <p>为什么需要这道防线：前端隐藏入口不能替代服务端校验——绕过前端直调
 * {@code POST /api/v1/indicators}、{@code POST /api/v1/plans}、
 * {@code POST /api/v1/tasks} 仍可提前操作下一年度的指标与任务。
 * 本类只做纯判定（不查库），目标年由调用方解析后传入
 * （{@link com.sism.shared.infrastructure.year.CycleYearResolver}）。
 */
public final class YearOpenGuard {

    /** 战略发展部负责人（与 CYCLE_WRITE_ACCESS 同口径） */
    public static final String ROLE_STRATEGY_DEPT_HEAD = "ROLE_STRATEGY_DEPT_HEAD";

    /** 分管校领导（与 CYCLE_WRITE_ACCESS 同口径） */
    public static final String ROLE_VICE_PRESIDENT = "ROLE_VICE_PRESIDENT";

    private static final String ROLE_PREFIX = "ROLE_";

    /**
     * 归一化（去 {@code ROLE_} 前缀）后的战略发展部负责人角色码。
     * 2026-12-10 缺陷修复：归一化会把 {@code ROLE_STRATEGY_DEPT_HEAD} 剥成
     * {@code STRATEGY_DEPT_HEAD}，判定基准必须也是去前缀形态，否则两类形态
     * 都匹配不上、战略部账号会被误拒。
     */
    private static final String NORMALIZED_STRATEGY_DEPT_HEAD = "STRATEGY_DEPT_HEAD";

    /** 归一化（去 {@code ROLE_} 前缀）后的分管校领导角色码 */
    private static final String NORMALIZED_VICE_PRESIDENT = "VICE_PRESIDENT";

    private YearOpenGuard() {
    }

    /**
     * 校验目标年度是否对当前账号开放（当前自然年取系统日期）。
     *
     * @param targetYear 目标年度（可为 null，null 表示无法解析 → 放行）
     * @param roleCodes  当前账号的角色码（{@link #roleCodes(Collection)} 归一后的结果）
     * @throws BusinessConflictException 目标年为未来年且账号不是战略发展部角色
     */
    public static void assertYearOpen(Integer targetYear, Collection<String> roleCodes) {
        assertYearOpen(targetYear, roleCodes, LocalDate.now().getYear());
    }

    /**
     * 校验目标年度是否对当前账号开放（当前年度显式传入，供单测固定边界）。
     *
     * @param targetYear  目标年度（可为 null → 放行）
     * @param roleCodes   当前账号的角色码
     * @param currentYear 当前自然年
     * @throws BusinessConflictException 目标年为未来年且账号不是战略发展部角色
     */
    public static void assertYearOpen(Integer targetYear, Collection<String> roleCodes, int currentYear) {
        if (isYearOpen(targetYear, roleCodes, currentYear)) {
            return;
        }
        throw new BusinessConflictException(String.format(
                Locale.ROOT,
                "非战略发展部账号不能操作 %d 年度（当前年度 %d）",
                targetYear,
                currentYear));
    }

    /**
     * 纯判定：目标年是否对当前账号开放（不抛异常）。
     */
    public static boolean isYearOpen(Integer targetYear, Collection<String> roleCodes, int currentYear) {
        if (targetYear == null) {
            return true;
        }
        if (targetYear <= currentYear) {
            return true;
        }
        return hasStrategyYearWriteRole(roleCodes);
    }

    /**
     * 是否为可操作未来年度的战略发展部角色。
     */
    public static boolean hasStrategyYearWriteRole(Collection<String> roleCodes) {
        if (roleCodes == null || roleCodes.isEmpty()) {
            return false;
        }
        for (String roleCode : roleCodes) {
            String normalized = normalizeRoleCode(roleCode);
            if (NORMALIZED_STRATEGY_DEPT_HEAD.equals(normalized) || NORMALIZED_VICE_PRESIDENT.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从登录用户取角色码；用户缺失时返回空集合（等同无角色）。
     */
    public static Collection<String> roleCodes(CurrentUser currentUser) {
        return currentUser == null ? List.of() : roleCodes(currentUser.getAuthorities());
    }

    /**
     * 从 Spring Security authorities 取角色码（保持原始形态，判定时再归一）。
     */
    public static Collection<String> roleCodes(Collection<? extends GrantedAuthority> authorities) {
        if (authorities == null || authorities.isEmpty()) {
            return List.of();
        }
        List<String> roleCodes = new ArrayList<>(authorities.size());
        for (GrantedAuthority authority : authorities) {
            if (authority != null && authority.getAuthority() != null) {
                roleCodes.add(authority.getAuthority());
            }
        }
        return roleCodes;
    }

    /**
     * 角色码归一：去空白、转大写、去掉 {@code ROLE_} 前缀——
     * 兼容库里存 {@code STRATEGY_DEPT_HEAD} 与 Spring Security 的
     * {@code ROLE_STRATEGY_DEPT_HEAD} 两种形态。
     */
    private static String normalizeRoleCode(String roleCode) {
        String normalized = roleCode == null ? "" : roleCode.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith(ROLE_PREFIX)) {
            normalized = normalized.substring(ROLE_PREFIX.length());
        }
        return normalized;
    }
}
