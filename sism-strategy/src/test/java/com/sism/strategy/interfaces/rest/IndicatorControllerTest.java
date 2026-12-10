package com.sism.strategy.interfaces.rest;

import com.sism.common.ApiResponse;
import com.sism.common.PageResult;
import com.sism.shared.application.dto.CurrentUser;
import com.sism.organization.domain.OrganizationRepository;
import com.sism.strategy.application.BatchIndicatorDistributionApplicationService;
import com.sism.strategy.application.DistributedPlanMutationBlockedException;
import com.sism.strategy.application.StrategyApplicationService;
import com.sism.strategy.domain.indicator.Indicator;
import com.sism.strategy.domain.indicator.IndicatorStatus;
import com.sism.task.infrastructure.persistence.JpaTaskRepositoryInternal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Constructor;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;

class IndicatorControllerTest {

    private StrategyApplicationService strategyApplicationService;
    private BatchIndicatorDistributionApplicationService batchIndicatorDistributionApplicationService;
    private OrganizationRepository organizationRepository;
    private JpaTaskRepositoryInternal jpaTaskRepository;
    private JdbcTemplate jdbcTemplate;
    private NamedParameterJdbcTemplate namedParameterJdbcTemplate;
    /** 2026-12-09（超管组织全量读）：列表读口径判定 mock，默认 false（维持按归属组织过滤） */
    private com.sism.organization.application.OrgReadScopeResolver orgReadScopeResolver;
    private IndicatorController controller;

    @BeforeEach
    void setUp() {
        strategyApplicationService = mock(StrategyApplicationService.class);
        batchIndicatorDistributionApplicationService = mock(BatchIndicatorDistributionApplicationService.class);
        organizationRepository = mock(OrganizationRepository.class);
        jpaTaskRepository = mock(JpaTaskRepositoryInternal.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        namedParameterJdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        orgReadScopeResolver = mock(com.sism.organization.application.OrgReadScopeResolver.class);

        controller = instantiateController();

        stubJdbcQueries();
    }

    /** 2026-10-26 数据隔离（R13）：战略发展部账号保留全量视图 */
    private com.sism.shared.application.dto.CurrentUser strategyUser() {
        return new com.sism.shared.application.dto.CurrentUser(
                1L, "zlb_admin", "战略部管理员", null, 35L, java.util.List.of());
    }

    /** 2026-10-26 数据隔离（R13）：部门账号按本部门过滤 */
    private com.sism.shared.application.dto.CurrentUser deptUser(Long orgId) {
        return new com.sism.shared.application.dto.CurrentUser(
                2L, "dept_user", "部门账号", null, orgId, java.util.List.of());
    }

    /** 2026-12-09（超管组织全量读）：超管组织（sys_org id=1000, type='admin'）成员 */
    private com.sism.shared.application.dto.CurrentUser adminOrgUser() {
        return new com.sism.shared.application.dto.CurrentUser(
                3L, "feidong", "超管组织成员", null, 1000L, java.util.List.of());
    }

    @Test
    @DisplayName("2026-10-26 数据隔离（R13）：部门账号的指标列表按本部门过滤，不返回全量")
    void shouldScopeIndicatorListToCallerOrgForDepartmentUsers() {
        Indicator indicator = createIndicator(2004L, 41003L);
        // 2026-12-09（超管组织全量读）：functional/academic 组织不走全量口径（显式断言过滤行为不变）
        when(orgReadScopeResolver.isFullReadOrg(59L)).thenReturn(false);
        when(strategyApplicationService.getIndicatorsByVisibleOrg(eq(2026), eq(59L), eq(false), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 20), 1));

        controller.listIndicators(0, 20, null, null, 2026, deptUser(59L));

        verify(strategyApplicationService, never()).getIndicatorsByYear(anyInt(), any(Pageable.class));
        verify(strategyApplicationService).getIndicatorsByVisibleOrg(eq(2026), eq(59L), eq(false), any(Pageable.class));
    }

    @Test
    @DisplayName("2026-12-09（超管组织全量读）：admin 组织成员的指标列表不按归属组织过滤，返回全量")
    void shouldKeepFullVisibilityForAdminOrgUsers() {
        Indicator indicator = createIndicator(2004L, 41003L);
        when(orgReadScopeResolver.isFullReadOrg(1000L)).thenReturn(true);
        when(strategyApplicationService.getIndicatorsByYear(2026, PageRequest.of(0, 20)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 20), 1));

        controller.listIndicators(0, 20, null, null, 2026, adminOrgUser());

        verify(strategyApplicationService).getIndicatorsByYear(2026, PageRequest.of(0, 20));
        verify(strategyApplicationService, never())
                .getIndicatorsByVisibleOrg(any(), any(), anyBoolean(), any(Pageable.class));
    }

    @Test
    @DisplayName("2026-10-26 数据隔离（R13）：战略发展部账号保留全量视图")
    void shouldKeepFullVisibilityForStrategyDeptUsers() {
        Indicator indicator = createIndicator(2004L, 41003L);
        when(strategyApplicationService.getIndicatorsByYear(2026, PageRequest.of(0, 20)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 20), 1));

        controller.listIndicators(0, 20, null, null, 2026, strategyUser());

        verify(strategyApplicationService).getIndicatorsByYear(2026, PageRequest.of(0, 20));
        verify(strategyApplicationService, never())
                .getIndicatorsByVisibleOrg(any(), any(), anyBoolean(), any(Pageable.class));
    }

    @Test
    @DisplayName("listIndicators should populate cycleId and year from task-plan-cycle chain")
    void shouldPopulateCycleIdAndYearWhenListingIndicators() {
        Indicator indicator = createIndicator(2004L, 41003L);
        when(strategyApplicationService.getIndicatorsByYear(2026, PageRequest.of(0, 1)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 1), 1));

        ResponseEntity<ApiResponse<PageResult<IndicatorController.IndicatorResponse>>> response =
                controller.listIndicators(0, 1, null, null, 2026, strategyUser());

        IndicatorController.IndicatorResponse item = response.getBody().getData().getItems().get(0);
        assertEquals(4L, item.getCycleId());
        assertEquals(2026, item.getYear());
        assertEquals(41003L, item.getTaskId());
        verify(strategyApplicationService).getIndicatorsByYear(2026, PageRequest.of(0, 1));
    }

    @Test
    @DisplayName("searchIndicators should return a paged list when keyword is absent")
    void shouldReturnPagedIndicatorsWhenSearchKeywordIsAbsent() {
        Indicator indicator = createIndicator(2006L, 41003L);
        when(strategyApplicationService.getIndicators(PageRequest.of(0, 5)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 5), 1));

        ResponseEntity<ApiResponse<List<IndicatorController.IndicatorResponse>>> response =
                controller.searchIndicators(null, 0, 5);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(1, response.getBody().getData().size());
        assertEquals(2006L, response.getBody().getData().get(0).getId());
        verify(strategyApplicationService).getIndicators(PageRequest.of(0, 5));
    }

    @Test
    @DisplayName("getIndicatorById should populate cycleId and year from task-plan-cycle chain")
    void shouldPopulateCycleIdAndYearWhenGettingById() {
        Indicator indicator = createIndicator(2005L, 41003L);
        when(strategyApplicationService.getIndicatorById(2005L)).thenReturn(indicator);

        ResponseEntity<ApiResponse<IndicatorController.IndicatorResponse>> response =
                controller.getIndicatorById(2005L);

        IndicatorController.IndicatorResponse item = response.getBody().getData();
        assertNotNull(item);
        assertEquals(4L, item.getCycleId());
        assertEquals(2026, item.getYear());
        assertEquals(41003L, item.getTaskId());
        verifyNoInteractions(jpaTaskRepository);
    }

    @Test
    @DisplayName("sendIndicatorReminder should use owner-org filtered lookup before dispatching reminder")
    void shouldRejectReminderWhenIndicatorIsNotOwnedByCurrentUser() {
        Indicator indicator = createIndicator(3005L, 41003L);
        indicator.setOwnerOrg(new com.sism.organization.domain.SysOrg());
        indicator.getOwnerOrg().setId(35L);
        indicator.getOwnerOrg().setName("责任组织");
        indicator.setTargetOrg(new com.sism.organization.domain.SysOrg());
        indicator.getTargetOrg().setId(61L);
        indicator.getTargetOrg().setName("目标组织");
        when(strategyApplicationService.getIndicatorByIdAndOwnerOrgId(3005L, 99L))
                .thenThrow(new IllegalArgumentException("Indicator not found for owner org: 3005"));

        CurrentUser currentUser = new CurrentUser(
                9L,
                "tester",
                "Tester",
                null,
                99L,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_STRATEGY_DEPT"))
        );

        ResponseEntity<ApiResponse<Map<String, Object>>> response =
                controller.sendIndicatorReminder(3005L, new IndicatorController.ReminderRequest(), currentUser);

        assertEquals(403, response.getStatusCode().value());
        assertFalse(response.getBody().isSuccess());
        verify(strategyApplicationService).getIndicatorByIdAndOwnerOrgId(3005L, 99L);
    }

    @Test
    @DisplayName("deleteIndicator should return specific conflict message when plan is distributed")
    void shouldReturnSpecificConflictMessageWhenDeletingDistributedPlanIndicator() {
        doThrow(new DistributedPlanMutationBlockedException("当前任务已下发，不能重复导入或下发"))
                .when(strategyApplicationService)
                .deleteIndicator(2007L);

        ResponseEntity<ApiResponse<Void>> response = controller.deleteIndicator(2007L);

        assertEquals(409, response.getStatusCode().value());
        assertFalse(response.getBody().isSuccess());
        assertEquals("当前任务已下发，不能重复导入或下发", response.getBody().getMessage());
        verify(strategyApplicationService).deleteIndicator(2007L);
    }

    // ==================== 2026-10-31（P-02 后端兜底）用户面直改守卫 ====================

    @Test
    @DisplayName("P-02：updateIndicator（PUT 用户面入口）必须先过「已下发指标直改守卫」，拦截时不再进入更新链路")
    void shouldRunUserSurfaceEditGuardBeforeUpdatingIndicator() {
        doThrow(new com.sism.exception.BusinessConflictException("已下发指标的修改请通过异动审批进行"))
                .when(strategyApplicationService)
                .assertIndicatorEditableFromUserInterface(2008L);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> controller.updateIndicator(2008L, new IndicatorController.UpdateIndicatorRequest(), null)
        );

        verify(strategyApplicationService).assertIndicatorEditableFromUserInterface(2008L);
        // 守卫拦下后不进入更新链路；BusinessConflictException（409）由全局处理器原文透传
        verify(strategyApplicationService, never()).updateIndicator(
                any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("P-02：守卫放行（计划未下发）时 PUT 更新链路照常执行")
    void shouldContinueUpdateWhenGuardAllowsEdit() {
        // 2026-11-05（R8）：更新入口会先回查「指标真实归属组织」做组织维度授权判定，
        // 故这里要给出归属组织（职能部门）—— 归属不是战略部 → 放行，
        // 与「职能部门维护本部门指标」的既有口径一致。
        when(strategyApplicationService.getIndicatorById(2008L))
                .thenReturn(createIndicator(2008L, 41003L));
        doThrow(new DistributedPlanMutationBlockedException("当前任务已下发，不能重复导入或下发"))
                .when(strategyApplicationService)
                .updateIndicator(eq(2008L), any(), any(), any(), any(), any(), any(), any(), any());

        ResponseEntity<ApiResponse<IndicatorController.IndicatorResponse>> response =
                controller.updateIndicator(2008L, new IndicatorController.UpdateIndicatorRequest(), null);

        verify(strategyApplicationService).assertIndicatorEditableFromUserInterface(2008L);
        // 守卫（mock 缺省放行）未抛异常，链路继续走到 service 更新；此处借既有
        // DistributedPlanMutationBlockedException → 409 转换验证更新链路确实被走到
        assertEquals(409, response.getStatusCode().value());
    }

    // ==================== 2026-12-10（年度开放兜底校验）创建类写端点 ====================

    /** 当前自然年 / 下一年由系统日期推导，测试不依赖运行时刻 */
    private static int currentYear() {
        return java.time.LocalDate.now().getYear();
    }

    private com.sism.shared.application.dto.CurrentUser userWithRoles(Long orgId, String... roleCodes) {
        return new com.sism.shared.application.dto.CurrentUser(
                9L, "tester", "Tester", null, orgId,
                java.util.Arrays.stream(roleCodes)
                        .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new)
                        .collect(java.util.stream.Collectors.toList()));
    }

    private void stubCycleYear(Long id, Integer year) {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), eq(id)))
                .thenReturn(year == null ? List.of() : List.of(year));
    }

    @Test
    @DisplayName("年度兜底：非战略部账号 distribute 未来年指标 → 409 拒绝，不进入分发链路")
    void shouldRejectDistributeOfFutureYearIndicatorForNonStrategyDeptUser() {
        int nextYear = currentYear() + 1;
        when(strategyApplicationService.getIndicatorById(3001L))
                .thenReturn(createIndicator(3001L, 41003L));
        stubCycleYear(3001L, nextYear);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> controller.distributeIndicator(
                        3001L, null, null, null, userWithRoles(59L, "ROLE_REPORTER")));

        verify(strategyApplicationService, never()).distributeIndicator(any(), any(), any());
    }

    @Test
    @DisplayName("年度兜底：战略发展部账号 distribute 未来年指标 → 放行")
    void shouldAllowDistributeOfFutureYearIndicatorForStrategyDeptHead() {
        int nextYear = currentYear() + 1;
        when(strategyApplicationService.getIndicatorById(3002L))
                .thenReturn(createIndicator(3002L, 41003L));
        stubCycleYear(3002L, nextYear);
        when(strategyApplicationService.distributeIndicator(eq(3002L), any(), any()))
                .thenReturn(createIndicator(3002L, 41003L));

        ResponseEntity<ApiResponse<IndicatorController.IndicatorResponse>> response =
                controller.distributeIndicator(
                        3002L, null, null, null, userWithRoles(35L, "ROLE_STRATEGY_DEPT_HEAD"));

        assertEquals(200, response.getStatusCode().value());
        verify(strategyApplicationService).distributeIndicator(eq(3002L), any(), any());
    }

    @Test
    @DisplayName("年度兜底：非战略部账号 distribute 当年指标 → 放行")
    void shouldAllowDistributeOfCurrentYearIndicatorForNonStrategyDeptUser() {
        when(strategyApplicationService.getIndicatorById(3003L))
                .thenReturn(createIndicator(3003L, 41003L));
        stubCycleYear(3003L, currentYear());
        when(strategyApplicationService.distributeIndicator(eq(3003L), any(), any()))
                .thenReturn(createIndicator(3003L, 41003L));

        ResponseEntity<ApiResponse<IndicatorController.IndicatorResponse>> response =
                controller.distributeIndicator(
                        3003L, null, null, null, userWithRoles(59L, "ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(strategyApplicationService).distributeIndicator(eq(3003L), any(), any());
    }

    @Test
    @DisplayName("年度兜底：目标年解析不到（断链草稿）→ 放行")
    void shouldAllowDistributeWhenTargetYearUnresolvable() {
        when(strategyApplicationService.getIndicatorById(3004L))
                .thenReturn(createIndicator(3004L, 41003L));
        // 不 stub queryForList → mock 返回 null → resolver 兜底 null → 放行
        when(strategyApplicationService.distributeIndicator(eq(3004L), any(), any()))
                .thenReturn(createIndicator(3004L, 41003L));

        ResponseEntity<ApiResponse<IndicatorController.IndicatorResponse>> response =
                controller.distributeIndicator(
                        3004L, null, null, null, userWithRoles(59L, "ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(strategyApplicationService).distributeIndicator(eq(3004L), any(), any());
    }

    @Test
    @DisplayName("年度兜底：非战略部账号创建未来年任务下的指标 → 拒绝（taskId 反查）")
    void shouldRejectCreateIndicatorForFutureYearTask() {
        IndicatorController.CreateIndicatorRequest request = new IndicatorController.CreateIndicatorRequest();
        request.setIndicatorDesc("提前下发指标");
        request.setTaskId(41003L);
        request.setOwnerOrgId(59L);
        stubCycleYear(41003L, currentYear() + 1);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> controller.createIndicator(request, userWithRoles(59L, "ROLE_REPORTER")));

        verify(strategyApplicationService, never()).createIndicator(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("年度兜底：批量分发命中未来年任务（新建分支）→ 整批拒绝，不入分发链路")
    void shouldRejectBatchDistributeOfFutureYearTaskForNonStrategyDeptUser() {
        com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsRequest request =
                new com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsRequest();
        com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsRequest.Item item =
                new com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsRequest.Item();
        item.setIndicatorDesc("批量新建指标");
        item.setTaskId(41003L);
        item.setOwnerOrgId(59L);
        item.setTargetOrgId(61L);
        request.setIndicators(List.of(item));
        stubCycleYear(41003L, currentYear() + 1);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> controller.batchDistributeIndicators(request, userWithRoles(59L, "ROLE_REPORTER")));

        verify(batchIndicatorDistributionApplicationService, never()).distribute(any());
    }

    @Test
    @DisplayName("listIndicators should use named parameters for task and report lookups")
    void shouldUseNamedParameterQueriesForIndicatorAggregation() {
        Indicator indicator = createIndicator(2004L, 41003L);
        when(strategyApplicationService.getIndicatorsByYear(2026, PageRequest.of(0, 1)))
                .thenReturn(new PageImpl<>(List.of(indicator), PageRequest.of(0, 1), 1));

        controller.listIndicators(0, 1, null, null, 2026, strategyUser());

        verify(namedParameterJdbcTemplate).queryForList(
                contains("FROM public.sys_task"),
                any(MapSqlParameterSource.class)
        );
        verify(namedParameterJdbcTemplate).queryForList(
                contains("FROM public.plan_report_indicator"),
                any(MapSqlParameterSource.class)
        );
        verifyNoMoreInteractions(jpaTaskRepository);
    }

    private IndicatorController instantiateController() {
        try {
            Constructor<IndicatorController> constructor = IndicatorController.class.getDeclaredConstructor(
                    com.sism.strategy.application.IndicatorMutationService.class,
                    // 2026-10-30（异动驳回后重报/取消闭环）：「取消异动」终态动作走工作流应用服务
                    com.sism.workflow.application.BusinessWorkflowApplicationService.class,
                    StrategyApplicationService.class,
                    BatchIndicatorDistributionApplicationService.class,
                    OrganizationRepository.class,
                    JpaTaskRepositoryInternal.class,
                    JdbcTemplate.class,
                    NamedParameterJdbcTemplate.class,
                    Class.forName("com.sism.iam.application.service.UserNotificationService"),
                    // 2026-10-24 跨窗口数据同步：新增广播端口依赖（本测试不触发，传 null）
                    Class.forName("com.sism.shared.domain.notification.DataChangeBroadcaster"),
                    // 2026-11-05（学院指标直发改造）：组织维度校验依赖
                    com.sism.strategy.infrastructure.StrategyOrgProperties.class,
                    // 2026-11-05（R6-R9）：指标写入的组织维度授权守卫依赖
                    com.sism.strategy.application.StrategyOrgWriteGuard.class,
                    // 2026-12-09（超管组织全量读）：列表读口径的组织类型判定依赖
                    com.sism.organization.application.OrgReadScopeResolver.class,
                    // 2026-12-10（年度开放兜底校验）：目标年反查依赖
                    com.sism.shared.infrastructure.year.CycleYearResolver.class
            );
            Object userNotificationService = null;
            return constructor.newInstance(
                    new com.sism.strategy.application.IndicatorMutationService(
                            jdbcTemplate,
                            // 2026-10-20：异动新增权重闭合校验依赖（本测试不触发异动，传 null）
                            null,
                            null,
                            null,
                            null,
                            // 2026-11-05：下发/异动互斥守卫（本测试不触发异动，传 null）
                            null,
                            // 2026-10-21：任务改名异动留痕依赖（本测试不触发异动，传 null）
                            null,
                            // 2026-10-31：重发原地续链依赖（本测试不触发重发，传 null）
                            null,
                            null,
                            null,
                            // 2026-10-31 缺陷修复：重发后续链通知依赖（本测试不触发重发，传 null）
                            null,
                            null,
                            null,
                            null,
                            // 2026-11-14（新增行不落库）：同事务创建分支依赖（本测试不触发异动，传 null）
                            null,
                            null,
                            null),
                    // 取消异动依赖（本测试不触发取消，传 null）
                    null,
                    strategyApplicationService,
                    batchIndicatorDistributionApplicationService,
                    organizationRepository,
                    jpaTaskRepository,
                    jdbcTemplate,
                    namedParameterJdbcTemplate,
                    userNotificationService,
                    null,
                    // 2026-11-05：战略发展部 org id 配置
                    new com.sism.strategy.infrastructure.StrategyOrgProperties(),
                    // 2026-11-05（R6-R9）：组织维度授权守卫
                    new com.sism.strategy.application.StrategyOrgWriteGuard(
                            new com.sism.strategy.infrastructure.StrategyOrgProperties()),
                    // 2026-12-09（超管组织全量读）：列表读口径判定（org.type=admin → 全量）
                    orgReadScopeResolver,
                    // 2026-12-10（年度开放兜底校验）：目标年反查（真实实例打在 mocked jdbcTemplate 上，
                    // 年度数据由各用例 stub jdbcTemplate.queryForList 控制）
                    new com.sism.shared.infrastructure.year.CycleYearResolver(jdbcTemplate)
            );
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Failed to create IndicatorController for test", ex);
        }
    }

    private void stubJdbcQueries() {
        when(namedParameterJdbcTemplate.queryForList(
                contains("FROM public.sys_task"),
                any(MapSqlParameterSource.class)
        )).thenReturn(List.of(Map.of(
                "task_id", 41003L,
                "task_name", "重点任务",
                "task_type", "QUANTITATIVE",
                "cycle_id", 4L,
                "year", 2026
        )));
        when(namedParameterJdbcTemplate.queryForList(
                contains("FROM public.plan_report_indicator"),
                any(MapSqlParameterSource.class)
        )).thenReturn(List.of());
    }

    private Indicator createIndicator(Long indicatorId, Long taskId) {
        Indicator indicator = new Indicator();
        indicator.setId(indicatorId);
        indicator.setTaskId(taskId);
        indicator.setIndicatorDesc("年度重点指标");
        indicator.setStatus(IndicatorStatus.DISTRIBUTED);
        indicator.setProgress(20);
        indicator.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        indicator.setUpdatedAt(LocalDateTime.of(2026, 1, 2, 0, 0));
        indicator.setWeightPercent(java.math.BigDecimal.TEN);
        indicator.setSortOrder(1);
        indicator.setType("定量");
        return indicator;
    }
}
