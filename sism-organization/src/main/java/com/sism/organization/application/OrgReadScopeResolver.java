package com.sism.organization.application;

import com.sism.organization.domain.OrgType;
import com.sism.organization.domain.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 2026-12-09（超管组织全量读）：列表读口径的组织类型判定。
 *
 * <p>产品定义：admin（校级管理）组织成员 = 只读看全校数据。看板聚合层已按
 * {@code DashboardScopeResolver}（orgType=admin → full scope）返回全量，但
 * 指标/任务列表层还按 owner org 过滤——超管组织（sys_org id=1000）名下无
 * 归属数据，列表接口返回空态。本类把「admin 组织 → 不按 owner org 过滤、
 * 返回全量」的口径贯通到列表层，与看板聚合层对齐。
 *
 * <p><b>只用于读列表</b>：写接口的组织维度收窄（如 {@code StrategyOrgWriteGuard}、
 * 任务写接口的角色判定）不经过本类，写权限不受影响；functional/academic
 * 组织维持既有按归属组织过滤的行为。
 */
@Component
@RequiredArgsConstructor
public class OrgReadScopeResolver {

    private final OrganizationRepository organizationRepository;

    /**
     * 判断所属组织是否享受列表全量读口径（sys_org.type='admin'）。
     *
     * <p>orgId 为空或组织查不到 → false：维持既有过滤行为，不向外扩大可见范围。
     */
    public boolean isFullReadOrg(Long orgId) {
        if (orgId == null) {
            return false;
        }
        return organizationRepository.findById(orgId)
                .map(org -> org.getType() == OrgType.admin)
                .orElse(false);
    }
}
