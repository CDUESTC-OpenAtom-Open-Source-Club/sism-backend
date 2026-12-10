package com.sism.strategy.interfaces.rest;

import com.sism.common.ApiResponse;
import com.sism.shared.application.dto.CurrentUser;
import com.sism.iam.application.service.UserNotificationService;
import com.sism.common.PageResult;
import com.sism.strategy.domain.indicator.IndicatorStatus;
import com.sism.organization.domain.SysOrg;
import com.sism.organization.domain.OrganizationRepository;
import com.sism.strategy.application.BatchIndicatorDistributionApplicationService;
import com.sism.strategy.application.DistributedPlanMutationBlockedException;
import com.sism.strategy.application.StrategyApplicationService;
import com.sism.strategy.domain.indicator.Indicator;
import com.sism.task.infrastructure.persistence.JpaTaskRepositoryInternal;
import com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsRequest;
import com.sism.strategy.interfaces.dto.BatchDistributeIndicatorsResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/v1/indicators")
@RequiredArgsConstructor
@Validated
@PreAuthorize("isAuthenticated()")
@Tag(name = "指标管理", description = "指标管理相关接口")
public class IndicatorController {

    /** 2026-11-05（minor 口径统一）：战略发展部 org id 不再在本类硬编码，统一走 StrategyOrgProperties 的兜底取法 */
    private static final String INDICATOR_WRITE_ACCESS =
            "hasAnyRole('REPORTER','STRATEGY_DEPT_HEAD','VICE_PRESIDENT')";
    private static final String INDICATOR_DELETE_ACCESS =
            "hasAnyRole('REPORTER','STRATEGY_DEPT_HEAD','VICE_PRESIDENT')";

    private record CurrentMonthIndicatorRoundState(Integer progress, boolean hasCurrentMonthFill) {}

    private static String currentReportMonth() {
        return java.time.YearMonth.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM"));
    }

    private final com.sism.strategy.application.IndicatorMutationService indicatorMutationService;
    /** 2026-10-30（异动驳回后重报/取消闭环）：「取消异动」终态动作走工作流应用服务。 */
    private final com.sism.workflow.application.BusinessWorkflowApplicationService businessWorkflowApplicationService;
    private final StrategyApplicationService strategyApplicationService;
    private final BatchIndicatorDistributionApplicationService batchIndicatorDistributionApplicationService;
    private final OrganizationRepository organizationRepository;
    private final JpaTaskRepositoryInternal jpaTaskRepository;
    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;
    private final UserNotificationService userNotificationService;
    /** 2026-10-24 跨窗口数据同步：草稿态指标直接增删改不走审批流、无审批通知可搭车，成功后广播。 */
    private final com.sism.shared.domain.notification.DataChangeBroadcaster dataChangeBroadcaster;
    /**
     * 2026-11-05（学院指标直发改造）：战略发展部 org id。
     * 指标写入接口补组织维度校验时使用（与 IndicatorMutationService.canInitiate 同一范式）。
     */
    private final com.sism.strategy.infrastructure.StrategyOrgProperties strategyOrgProperties;
    /**
     * 2026-11-05（R6/R7/R8/R9）：指标写入的组织维度授权守卫。
     * 判定基准是「指标当前的归属组织」，不是角色码——职能部门维护本部门指标不受影响。
     */
    private final com.sism.strategy.application.StrategyOrgWriteGuard strategyOrgWriteGuard;
    /**
     * 2026-12-09（超管组织全量读）：列表读口径的组织类型判定。
     * admin（校级）组织成员只读全量，与看板聚合层（DashboardScopeResolver）口径对齐；
     * 只作用于读列表，写接口的组织维度收窄不受影响。
     */
    private final com.sism.organization.application.OrgReadScopeResolver orgReadScopeResolver;
    /**
     * 2026-12-10（年度开放兜底校验）：创建类写端点的目标年反查（只读）。
     * 只接「创建新的未来年数据」的入口（创建指标 / 单条与批量分发）；
     * 更新、审批、撤回、催办等编辑既有数据的端点不接（见各端点内注释）。
     */
    private final com.sism.shared.infrastructure.year.CycleYearResolver cycleYearResolver;

    @GetMapping
    @Operation(summary = "分页获取所有指标")
    public ResponseEntity<ApiResponse<PageResult<IndicatorResponse>>> listIndicators(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long cycleId,
            @RequestParam(required = false) Integer year,
            @AuthenticationPrincipal CurrentUser currentUser) {
        Pageable pageable = PageRequest.of(page, size);
        Page<Indicator> indicatorPage;

        // 2026-10-26 数据隔离（R13）：部门账号只能看到归属本部门的指标；
        // 战略发展部保留全量视图。
        Long callerOrgId = currentUser == null ? null : currentUser.getOrgId();
        // 2026-11-05（minor 口径统一）：战略部 org id 走统一兜底取法，不再硬编码 35
        // 2026-12-09（超管组织全量读）：admin（校级）组织成员（如超管组织 1000）只读全量——
        // 与看板聚合层（DashboardScopeResolver orgType=admin → full）口径对齐；
        // functional/academic 组织照旧按归属组织过滤，写接口不受影响。
        boolean fullAccess = callerOrgId == null
                || Objects.equals(callerOrgId, strategyOrgProperties.resolveStrategyOrgId())
                || orgReadScopeResolver.isFullReadOrg(callerOrgId);

        if (!fullAccess) {
            indicatorPage = strategyApplicationService.getIndicatorsByVisibleOrg(year, callerOrgId, false, pageable);
        } else if (year != null) {
            // 按年份过滤：通过 cycle -> task -> indicator 关系链
            indicatorPage = strategyApplicationService.getIndicatorsByYear(year, pageable);
        } else if (status != null) {
            indicatorPage = strategyApplicationService.getIndicatorsByStatus(status, pageable);
        } else {
            indicatorPage = strategyApplicationService.getIndicators(pageable);
        }

        Map<Long, TaskMetaSnapshot> taskMetaMap = buildTaskMetaMap(indicatorPage.getContent());
        Map<Long, CurrentMonthIndicatorRoundState> currentMonthRoundStateMap =
                buildCurrentMonthIndicatorRoundStateMap(indicatorPage.getContent());
        PageResult<IndicatorResponse> result = PageResult.of(
                indicatorPage.getContent().stream()
                        .map(indicator -> toIndicatorResponse(
                                indicator,
                                taskMetaMap,
                                currentMonthRoundStateMap
                        ))
                        .toList(),
                (int) indicatorPage.getTotalElements(),
                page,
                size
        );
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @GetMapping("/{id}")
    @Operation(summary = "根据ID获取指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> getIndicatorById(@PathVariable Long id) {
        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorById(id);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.ok(ApiResponse.error(404, "Indicator not found"));
        }
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(indicator)));
    }

    @PostMapping("/{id}/reminders")
    @Operation(summary = "发送指标催办", description = "对滞后指标发送站内催办通知")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    public ResponseEntity<ApiResponse<Map<String, Object>>> sendIndicatorReminder(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) ReminderRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        if (currentUser == null) {
            return ResponseEntity.status(401).body(ApiResponse.error(2000, "未登录"));
        }

        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorByIdAndOwnerOrgId(id, currentUser.getOrgId());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(403).body(ApiResponse.error(403, "当前用户无权催办该指标"));
        }
        if (indicator.getOwnerOrg() == null || indicator.getTargetOrg() == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "指标缺少组织信息，无法催办"));
        }
        Integer progress = indicator.getProgress() != null ? indicator.getProgress() : 0;
        if (progress >= 50) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "当前指标未滞后，无需催办"));
        }

        try {
            UserNotificationService.ReminderResult result = userNotificationService.createReminderNotification(
                    indicator.getId(),
                    indicator.getIndicatorDesc(),
                    indicator.getTargetOrg().getId(),
                    indicator.getTargetOrg().getName(),
                    currentUser.getId(),
                    currentUser.getRealName() != null ? currentUser.getRealName() : currentUser.getUsername(),
                    currentUser.getOrgId(),
                    request != null ? request.getSource() : "DASHBOARD",
                    request != null ? request.getReason() : null
            );

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("reminderId", result.reminderId());
            response.put("indicatorId", result.indicatorId());
            response.put("sentCount", result.sentCount());
            response.put("lastRemindedAt", result.lastRemindedAt());
            response.put("remindCount", result.remindCount());
            response.put("cooldownUntil", result.cooldownUntil());
            return ResponseEntity.ok(ApiResponse.success("催办通知发送成功", response));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(409).body(ApiResponse.error(409, "当前指标暂不允许催办"));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "催办请求不合法"));
        }
    }

    @PostMapping("/reminders/statuses")
    @Operation(summary = "批量查询指标催办状态", description = "按当前用户维度查询指标最近一次催办状态")
    public ResponseEntity<ApiResponse<List<ReminderStatusResponse>>> getIndicatorReminderStatuses(
            @Valid @RequestBody ReminderStatusQueryRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        if (currentUser == null) {
            return ResponseEntity.status(401).body(ApiResponse.error(2000, "未登录"));
        }
        if (request == null || request.getIndicatorIds() == null || request.getIndicatorIds().isEmpty()) {
            return ResponseEntity.ok(ApiResponse.success(List.of()));
        }

        Map<Long, UserNotificationService.ReminderStatus> statuses =
                userNotificationService.getReminderStatuses(request.getIndicatorIds(), currentUser.getId());
        List<ReminderStatusResponse> response = request.getIndicatorIds().stream()
                .map(indicatorId -> {
                    UserNotificationService.ReminderStatus status = statuses.get(indicatorId);
                    return new ReminderStatusResponse(
                            indicatorId,
                            status == null || status.canRemind(),
                            status != null ? status.lastRemindedAt() : null,
                            status != null ? status.remindCount() : 0,
                            status != null ? status.cooldownUntil() : null
                    );
                })
                .toList();
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "创建新指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> createIndicator(
            @Valid @RequestBody CreateIndicatorRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 兼容两种请求格式：
        // 1) 旧格式：indicatorName + departmentId
        // 2) 新格式：indicatorDesc + taskId + ownerOrgId + targetOrgId + parentIndicatorId
        // 2026-12-10（年度开放兜底校验）：创建指标是「创建新的未来年数据」入口——
        // 非战略发展部账号不能绕过前端年份门禁直建未来年指标；目标年按 taskId → cycleId
        // 反查（都缺则解析不到 → 放行，交给既有业务校验）。编辑既有指标（PUT）不接此守卫。
        assertYearOpenForCreate(currentUser, null, request.getTaskId(), request.getCycleId());
        String description = firstNonBlank(
                request.getIndicatorDesc(),
                request.getDescription(),
                request.getIndicatorName()
        );
        String indicatorType = requireIndicatorType(
                request.getType(),
                request.getType1(),
                request.getIndicatorType()
        );
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("指标描述不能为空");
        }

        Long ownerOrgId = request.getOwnerOrgId() != null ? request.getOwnerOrgId() : request.getDepartmentId();
        if (ownerOrgId == null) {
            throw new IllegalArgumentException("责任组织不能为空");
        }
        Long targetOrgId = request.getTargetOrgId() != null ? request.getTargetOrgId() : ownerOrgId;

        SysOrg ownerOrg = organizationRepository.findById(ownerOrgId)
                .orElseThrow(() -> new IllegalArgumentException("责任组织未找到: " + ownerOrgId));
        SysOrg targetOrg = organizationRepository.findById(targetOrgId)
                .orElseThrow(() -> new IllegalArgumentException("目标组织未找到: " + targetOrgId));

        // 2026-11-05（学院指标直发改造）：补组织维度校验（见 assertStrategyOwnedWrite 的说明）
        assertStrategyOwnedWrite(currentUser, ownerOrgId);

        try {
            // 2026-11-13 用户拍板（编辑/发起两级校验语义）：表单保存入口跳过单条落库即校验——
            // 新增/编辑随便填随便改（右上角权重合计只做实时展示），真正的限制拦截在
            // 「发起异动/发起审批」（前端 submitMutationDraft 门禁 + initiateBatch 闭合校验）。
            // 导入链（service 内部调用）保持单条即校验不受影响。
            Indicator created = strategyApplicationService.createIndicator(
                    description,
                    ownerOrg,
                    targetOrg,
                    request.getTaskId(),
                    request.getParentIndicatorId(),
                    indicatorType,
                    request.getWeightPercent(),
                    request.getSortOrder(),
                    request.getRemark(),
                    request.getProgress(),
                    request.getCycleId(),
                    true
            );
            dataChangeBroadcaster.publishDataChanged("INDICATOR", created.getId());
            return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(created)));
        } catch (DistributedPlanMutationBlockedException ex) {
            return distributedPlanBlockedResponse(ex);
        }
    }

    @PutMapping("/{id}")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "更新指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> updateIndicator(
            @PathVariable Long id,
            @Valid @RequestBody UpdateIndicatorRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-10-31（P-02 后端兜底）用户面直改守卫：已下发/审批中计划的指标修改
        // 必须走异动审批（在审异动时文案区分）。BusinessConflictException 由全局
        // 处理器原文透传（HTTP 409），此处无需捕获。守卫只挂在用户面入口——
        // service.updateIndicator 同是 Excel 导入覆盖更新与内部落库的共用通道，
        // 不能在服务层拦（层级理由见守卫方法 Javadoc）。
        strategyApplicationService.assertIndicatorEditableFromUserInterface(id);
        // 2026-11-05（R8）：组织维度校验以「指标真实归属组织」为基准。
        // 需求 3：战略部下发的数据在职能部门只读 —— 归属组织是战略部的指标，
        // 只允许战略部成员改写（系统管理员豁免）。归属组织是本部门的指标照旧放行，
        // 职能部门维护本部门指标是正常业务（本次改造不扩大改动面）。
        assertStrategyOwnedWrite(currentUser, resolveRealOwnerOrgId(id));
        SysOrg ownerOrg = request.getOwnerOrgId() != null
                ? organizationRepository.findById(request.getOwnerOrgId())
                    .orElseThrow(() -> new IllegalArgumentException("责任组织未找到: " + request.getOwnerOrgId()))
                : null;
        SysOrg targetOrg = request.getTargetOrgId() != null
                ? organizationRepository.findById(request.getTargetOrgId())
                    .orElseThrow(() -> new IllegalArgumentException("目标组织未找到: " + request.getTargetOrgId()))
                : null;
        String indicatorDesc = request.getIndicatorDesc();
        if ((indicatorDesc == null || indicatorDesc.isBlank()) && request.getIndicatorName() != null) {
            indicatorDesc = request.getIndicatorName();
        }
        try {
            Indicator updated = strategyApplicationService.updateIndicator(
                    id,
                    indicatorDesc,
                    request.getWeightPercent(),
                    request.getProgress(),
                    request.getSortOrder(),
                    request.getRemark(),
                    request.getTaskId(),
                    ownerOrg,
                    targetOrg
            );
            dataChangeBroadcaster.publishDataChanged("INDICATOR", updated.getId());
            return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(updated)));
        } catch (DistributedPlanMutationBlockedException ex) {
            return distributedPlanBlockedResponse(ex);
        }
    }

    @DeleteMapping("/{id}")
    @PreAuthorize(INDICATOR_DELETE_ACCESS)
    @Operation(summary = "删除指标")
    public ResponseEntity<ApiResponse<Void>> deleteIndicator(@PathVariable Long id) {
        try {
            strategyApplicationService.deleteIndicator(id);
            dataChangeBroadcaster.publishDataChanged("INDICATOR", id);
            return ResponseEntity.ok(ApiResponse.success());
        } catch (DistributedPlanMutationBlockedException ex) {
            return distributedPlanBlockedVoidResponse(ex);
        }
    }

    private ResponseEntity<ApiResponse<IndicatorResponse>> distributedPlanBlockedResponse(
            DistributedPlanMutationBlockedException ex) {
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(HttpStatus.CONFLICT.value(), ex.getMessage()));
    }

    private ResponseEntity<ApiResponse<Void>> distributedPlanBlockedVoidResponse(
            DistributedPlanMutationBlockedException ex) {
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(HttpStatus.CONFLICT.value(), ex.getMessage()));
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "提交指标审核")
    public ResponseEntity<ApiResponse<IndicatorResponse>> submitForReview(@PathVariable Long id) {
        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorById(id);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.ok(ApiResponse.error(404, "Indicator not found"));
        }
        Indicator submitted = strategyApplicationService.submitIndicatorForReview(indicator);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(submitted)));
    }

    @PostMapping("/{id}/submit-review")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "提交指标审核(旧版别名)")
    public ResponseEntity<ApiResponse<IndicatorResponse>> submitForReviewAlias(@PathVariable Long id) {
        return submitForReview(id);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "审核通过指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> approveIndicator(@PathVariable Long id) {
        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorById(id);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.ok(ApiResponse.error(404, "Indicator not found"));
        }
        Indicator approved = strategyApplicationService.approveIndicator(indicator);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(approved)));
    }

    @PostMapping("/{id}/approve-review")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "审核通过指标(旧版别名)")
    public ResponseEntity<ApiResponse<IndicatorResponse>> approveIndicatorAlias(@PathVariable Long id) {
        return approveIndicator(id);
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "拒绝指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> rejectIndicator(
            @PathVariable Long id,
            @Valid @RequestBody RejectRequest request) {
        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorById(id);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.ok(ApiResponse.error(404, "Indicator not found"));
        }
        // The current service doesn't accept a reason, we'll use a simple version
        Indicator rejected = strategyApplicationService.rejectIndicator(indicator);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(rejected)));
    }

    @PostMapping("/{id}/reject-review")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "拒绝指标(旧版别名)")
    public ResponseEntity<ApiResponse<IndicatorResponse>> rejectIndicatorAlias(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) RejectRequest request) {
        return rejectIndicator(id, request != null ? request : new RejectRequest());
    }

    @PostMapping("/{id}/distribute")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "分发指标到目标组织")
    public ResponseEntity<ApiResponse<IndicatorResponse>> distributeIndicator(
            @PathVariable Long id,
            @RequestParam(required = false) Long targetOrgId,
            @RequestParam(required = false) String customDesc,
            @RequestBody(required = false) DistributeIndicatorRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-11-05（R7）：组织维度校验以「指标真实归属组织」为基准 ——
        // 战略部下发的核心指标（owner=战略部）只允许战略部成员改投；
        // 归属组织是本部门的指标照旧放行（职能部门维护本部门指标不受影响）。
        assertStrategyOwnedWrite(currentUser, resolveRealOwnerOrgId(id));
        // 2026-12-10（年度开放兜底校验）：分发会在目标组织落地新指标，属「创建未来年数据」——
        // 非战略发展部账号不能分发未来年指标；目标年按指标自身（indicator → task → plan → cycle）反查。
        assertYearOpenForCreate(currentUser, id, null, null);
        Long resolvedTargetOrgId = targetOrgId;
        String resolvedCustomDesc = customDesc;

        if (request != null) {
            if (resolvedTargetOrgId == null) {
                resolvedTargetOrgId = request.getTargetOrgId();
            }
            if (resolvedTargetOrgId == null && request.getTargetOrgIds() != null && !request.getTargetOrgIds().isEmpty()) {
                resolvedTargetOrgId = request.getTargetOrgIds().get(0);
            }
            if (resolvedCustomDesc == null || resolvedCustomDesc.isBlank()) {
                resolvedCustomDesc = request.getCustomDesc();
            }
            if ((resolvedCustomDesc == null || resolvedCustomDesc.isBlank()) && request.getMessage() != null) {
                resolvedCustomDesc = request.getMessage();
            }
        }

        final Long finalTargetOrgId = resolvedTargetOrgId;
        SysOrg targetOrg = finalTargetOrgId != null
                ? organizationRepository.findById(finalTargetOrgId)
                    .orElseThrow(() -> new IllegalArgumentException("目标组织未找到: " + finalTargetOrgId))
                : null;

        Indicator distributed = strategyApplicationService.distributeIndicator(id, targetOrg, resolvedCustomDesc);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(distributed)));
    }

    @PostMapping("/{id}/withdraw")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "撤回已分发的指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> withdrawIndicator(
            @PathVariable Long id,
            @RequestBody(required = false) WithdrawRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-11-05（R9）：撤回同样按「指标真实归属组织」判定 ——
        // 战略部下发给职能部门的核心指标（owner=战略部），职能部门不得擅自撤回；
        // 撤回本部门指标不受影响。
        assertStrategyOwnedWrite(currentUser, resolveRealOwnerOrgId(id));
        Indicator withdrawn = strategyApplicationService.withdrawIndicator(
                id,
                request != null ? request.getReason() : null
        );
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(withdrawn)));
    }

    @PostMapping("/batch-withdraw")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "批量撤回指标(按所属和目标组织)")
    public ResponseEntity<ApiResponse<BatchWithdrawResponse>> batchWithdrawIndicators(
            @RequestBody @Valid BatchWithdrawRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-11-05（R9）：批量撤回原先完全信任请求里的 ownerOrgId，
        // 职能部门可传 ownerOrgId=35 把战略部下发的核心指标退回 DRAFT。
        // 这里按「请求声明的归属组织」先做一次组织维度判定：
        // 若声称要撤回战略部名下指标，操作者必须在战略部。
        assertStrategyOwnedWrite(currentUser, request.getOwnerOrgId());
        BatchWithdrawResponse result = strategyApplicationService.batchWithdrawIndicators(
                request.getOwnerOrgId(),
                request.getTargetOrgId(),
                request.getReason()
        );
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @PostMapping("/actions/batch-distribute")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "批量分发指标(分发页面专用)")
    public ResponseEntity<ApiResponse<BatchDistributeIndicatorsResponse>> batchDistributeIndicators(
            @RequestBody @Valid BatchDistributeIndicatorsRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-11-05（R6）：组织维度校验必须以「指标真实归属组织」为基准。
        //
        // 原实现用请求里声明的 ownerOrgId 作判据，而「复用已有指标」分支（indicatorId != null）
        // 允许不传 ownerOrgId —— 此时判据为 null → 校验直接 return → 组织维度整体失效。
        // 后果：职能部门账号可把 owner=战略部的核心指标直接下发到学院，
        // 既绕过「职能部门不得再向学院分发」，也违反「子指标必须 parent=核心指标」。
        // 故：indicatorId 分支一律回查指标自身落库的归属组织再判定。
        request.getIndicators().forEach(item -> {
            Long realOwnerOrgId = item.getIndicatorId() != null
                    ? resolveRealOwnerOrgId(item.getIndicatorId())
                    : item.getOwnerOrgId();
            assertStrategyOwnedWrite(currentUser, realOwnerOrgId);
        });
        // 2026-12-10（年度开放兜底校验）：批量分发同单条分发口径，逐条判定目标年——
        // 复用已有指标按指标反查、新建分支按任务反查；任一条命中未来年且账号
        // 非战略发展部即整批拒绝（异常在第一条违规处抛出，不入分发链路）。
        request.getIndicators().forEach(item -> assertYearOpenForCreate(
                currentUser, item.getIndicatorId(), item.getTaskId(), null));
        List<BatchIndicatorDistributionApplicationService.ItemCommand> commands = request.getIndicators().stream()
                .map(this::toBatchDistributionCommand)
                .toList();
        List<BatchDistributeIndicatorsResponse.ItemResult> items =
                batchIndicatorDistributionApplicationService.distribute(commands).stream()
                        .map(item -> new BatchDistributeIndicatorsResponse.ItemResult(
                                item.clientRequestId(),
                                item.indicatorId()
                        ))
                        .toList();

        return ResponseEntity.ok(ApiResponse.success(
                new BatchDistributeIndicatorsResponse(items.size(), items)
        ));
    }

    /**
     * 2026-11-05（学院指标直发改造 / R6-R9）：指标写入补<b>组织维度</b>校验。
     *
     * <p>为什么不能只看角色码：仓库里存在 27 个 {@code *_demo} 账号持有
     * {@code ROLE_STRATEGY_DEPT_HEAD} 但并不在战略发展部，只靠 {@code @PreAuthorize} 的角色码，
     * 它们仍能以战略部的名义写指标、发起分发。
     *
     * <p>口径：写入「战略发展部名下」的指标时，操作者必须也在战略发展部；
     * 其它归属组织不受影响（职能部门维护本部门指标是正常业务，不在本次改造范围）。
     *
     * <p>判定基准必须是指标<b>真实</b>的归属组织：请求里可空的 {@code ownerOrgId}
     * 不能当判据（批量分发的「复用已有指标」分支就是不传 ownerOrgId 的，
     * 拿它当判据等于组织维度校验直接失效）。
     */
    private void assertStrategyOwnedWrite(CurrentUser currentUser, Long ownerOrgId) {
        strategyOrgWriteGuard.assertOwnerOrgWriteAllowed(currentUser, ownerOrgId);
    }

    /**
     * 2026-12-10（年度开放兜底校验）：创建类写端点的目标年判定。
     *
     * <p>口径与前端年份门禁一致：目标年 {@code <=} 当前自然年放行；未来年仅战略发展部角色
     * （{@code ROLE_STRATEGY_DEPT_HEAD} / {@code ROLE_VICE_PRESIDENT}）放行；
     * 年份解析不到（id 缺失 / 反查断链）放行——只拦未来年，不替代既有业务校验。
     * 角色集合取登录态 authorities（与 {@code @PreAuthorize} 同源）。
     *
     * <p>只挂「创建新的未来年数据」的端点（创建指标 / 单条与批量分发）；
     * 更新、审批、撤回、催办等编辑既有数据的端点一律不接——战略部提前下发的
     * 未来年数据，职能部门照常填报维护，不受此守卫影响。
     *
     * @param currentUser 登录用户（null 按无角色处理）
     * @param indicatorId 指标 id（复用已有指标分支优先按它反查）
     * @param taskId      任务 id（新建分支）
     * @param cycleId     周期 id（兜底入参）
     */
    private void assertYearOpenForCreate(CurrentUser currentUser, Long indicatorId, Long taskId, Long cycleId) {
        Integer targetYear;
        if (indicatorId != null) {
            targetYear = cycleYearResolver.resolveByIndicatorId(indicatorId);
        } else if (taskId != null) {
            targetYear = cycleYearResolver.resolveByTaskId(taskId);
        } else {
            targetYear = cycleYearResolver.resolveByCycleId(cycleId);
        }
        com.sism.shared.domain.year.YearOpenGuard.assertYearOpen(
                targetYear,
                com.sism.shared.domain.year.YearOpenGuard.roleCodes(currentUser));
    }

    /**
     * 2026-11-05（R6/R7/R8/R9）：回查指标<b>真实</b>的归属组织 id。
     *
     * <p>用途：各写入口做组织维度授权判定前，必须先拿到指标自身落库的归属组织，
     * 而不是用请求里的归属/目标参数代替——否则调用方可以自己声明归属组织绕过校验。
     */
    private Long resolveRealOwnerOrgId(Long indicatorId) {
        if (indicatorId == null) {
            return null;
        }
        // getIndicatorById 在指标不存在时抛 IllegalArgumentException —— 这是对的：
        // 拿不到指标就谈不上判定归属组织，不应静默放行。
        Indicator indicator = strategyApplicationService.getIndicatorById(indicatorId);
        return indicator.getOwnerOrg() == null ? null : indicator.getOwnerOrg().getId();
    }

    private BatchIndicatorDistributionApplicationService.ItemCommand toBatchDistributionCommand(
            BatchDistributeIndicatorsRequest.Item item) {
        if (item.getIndicatorId() == null && item.getOwnerOrgId() == null) {
            throw new IllegalArgumentException("责任组织不能为空");
        }
        if (item.getIndicatorId() == null && item.getTaskId() == null) {
            throw new IllegalArgumentException("任务ID不能为空");
        }

        String indicatorDesc = null;
        String indicatorType = null;
        if (item.getIndicatorId() == null) {
            indicatorDesc = firstNonBlank(item.getIndicatorDesc(), item.getCustomDesc());
            indicatorType = requireIndicatorType(
                    item.getType(),
                    item.getType1(),
                    item.getIndicatorType()
            );
            if (indicatorDesc == null || indicatorDesc.isBlank()) {
                throw new IllegalArgumentException("指标描述不能为空");
            }
        }

        return new BatchIndicatorDistributionApplicationService.ItemCommand(
                item.getClientRequestId(),
                item.getIndicatorId(),
                indicatorDesc,
                indicatorType,
                item.getTaskId(),
                item.getParentIndicatorId(),
                item.getOwnerOrgId(),
                item.getTargetOrgId(),
                item.getWeightPercent(),
                item.getSortOrder(),
                item.getRemark(),
                item.getProgress(),
                item.getCustomDesc()
        );
    }

    @GetMapping("/search")
    @Operation(summary = "按关键词搜索指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> searchIndicators(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        List<Indicator> result;
        if (keyword == null || keyword.isBlank()) {
            int safePage = Math.max(page, 0);
            int safeSize = Math.max(size, 1);
            result = strategyApplicationService.getIndicators(PageRequest.of(safePage, safeSize)).getContent();
        } else {
            result = strategyApplicationService.searchIndicators(keyword);
        }
        List<IndicatorResponse> responses = toIndicatorResponses(result);
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @GetMapping("/task/{taskId}")
    @Operation(summary = "根据任务ID获取指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> getIndicatorsByTaskId(@PathVariable Long taskId) {
        List<Indicator> indicators = strategyApplicationService.getIndicatorsByTaskId(taskId);
        List<IndicatorResponse> responses = toIndicatorResponses(indicators);
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @GetMapping("/task/{taskId}/root")
    @Operation(summary = "根据任务ID获取根指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> getRootIndicatorsByTaskId(@PathVariable Long taskId) {
        List<IndicatorResponse> responses = toIndicatorResponses(strategyApplicationService.getRootIndicatorsByTaskId(taskId));
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @GetMapping("/owner/{orgId}")
    @Operation(summary = "根据所属组织ID获取指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> getIndicatorsByOwnerOrg(@PathVariable Long orgId) {
        List<IndicatorResponse> responses = toIndicatorResponses(strategyApplicationService.getIndicatorsByOwnerOrgId(orgId));
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @GetMapping("/target/{orgId}")
    @Operation(summary = "根据目标组织ID获取指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> getIndicatorsByTargetOrg(@PathVariable Long orgId) {
        List<IndicatorResponse> responses = toIndicatorResponses(strategyApplicationService.getIndicatorsByTargetOrgId(orgId));
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @GetMapping("/{id}/distribution-eligibility")
    @Operation(summary = "检查指标分发 eligibility")
    public ResponseEntity<ApiResponse<DistributionEligibilityResponse>> getDistributionEligibility(@PathVariable Long id) {
        Indicator indicator;
        try {
            indicator = strategyApplicationService.getIndicatorById(id);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.ok(ApiResponse.error(404, "Indicator not found"));
        }

        boolean eligible = Objects.equals(indicator.getStatus(), IndicatorStatus.DRAFT);
        String reason = eligible ? null : "Only draft indicators can be distributed";
        List<DistributionTargetOrgResponse> availableTargetOrgs = organizationRepository.findAll().stream()
                .filter(org -> Boolean.TRUE.equals(org.getIsActive()))
                .filter(org -> indicator.getOwnerOrg() == null || !Objects.equals(org.getId(), indicator.getOwnerOrg().getId()))
                .map(org -> new DistributionTargetOrgResponse(org.getId(), org.getName()))
                .toList();

        DistributionEligibilityResponse response = new DistributionEligibilityResponse(
                eligible,
                reason,
                availableTargetOrgs
        );
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @GetMapping("/{id}/distributed")
    @Operation(summary = "获取已分发的子指标")
    public ResponseEntity<ApiResponse<List<IndicatorResponse>>> getDistributedIndicators(@PathVariable Long id) {
        List<IndicatorResponse> responses = toIndicatorResponses(strategyApplicationService.getDistributedIndicators(id));
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @PostMapping("/{id}/breakdown")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "分解指标为子指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> breakdownIndicator(@PathVariable Long id) {
        Indicator brokenDown = strategyApplicationService.breakdownIndicator(id);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(brokenDown)));
    }

    @PostMapping("/{id}/activate")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "激活指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> activateIndicator(@PathVariable Long id) {
        Indicator activated = strategyApplicationService.activateIndicator(id);
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(activated)));
    }

    @PostMapping("/{id}/terminate")
    @PreAuthorize(INDICATOR_WRITE_ACCESS)
    @Operation(summary = "终止指标")
    public ResponseEntity<ApiResponse<IndicatorResponse>> terminateIndicator(
            @PathVariable Long id,
            @Valid @RequestBody TerminateRequest request) {
        Indicator terminated = strategyApplicationService.terminateIndicator(id, request.getReason());
        return ResponseEntity.ok(ApiResponse.success(toIndicatorResponse(terminated)));
    }

    // ==================== Helper Methods ====================

    private IndicatorResponse toIndicatorResponse(Indicator indicator) {
        return toIndicatorResponses(List.of(indicator)).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Indicator not found"));
    }

    private List<IndicatorResponse> toIndicatorResponses(List<Indicator> indicators) {
        if (indicators == null || indicators.isEmpty()) {
            return List.of();
        }

        Map<Long, TaskMetaSnapshot> taskMetaMap = buildTaskMetaMap(indicators);
        Map<Long, CurrentMonthIndicatorRoundState> currentMonthRoundStateMap =
                buildCurrentMonthIndicatorRoundStateMap(indicators);
        return indicators.stream()
                .map(indicator -> toIndicatorResponse(
                        indicator,
                        taskMetaMap,
                        currentMonthRoundStateMap))
                .toList();
    }

    private IndicatorResponse toIndicatorResponse(Indicator indicator,
                                                 Map<Long, TaskMetaSnapshot> taskMetaMap,
                                                 Map<Long, CurrentMonthIndicatorRoundState> currentMonthRoundStateMap) {
        IndicatorResponse response = new IndicatorResponse();
        response.setId(indicator.getId());
        response.setTaskId(indicator.getTaskId());
        if (indicator.getTaskId() != null) {
            TaskMetaSnapshot taskMeta = taskMetaMap.get(indicator.getTaskId());
            String taskName = taskMeta != null ? taskMeta.name() : null;
            if (taskName == null) {
                TaskFallbackSnapshot task = findTaskFallback(indicator.getTaskId());
                if (task != null) {
                    taskName = task.name();
                    response.setTaskType(task.taskType());
                } else {
                    taskName = "计划-" + indicator.getTaskId();
                }
            }
            response.setTaskName(taskName);
            if (response.getTaskType() == null) {
                response.setTaskType(taskMeta != null ? taskMeta.taskType() : null);
            }
            response.setCycleId(taskMeta != null ? taskMeta.cycleId() : null);
            response.setYear(taskMeta != null ? taskMeta.year() : null);
        }
        response.setIndicatorDesc(indicator.getIndicatorDesc());
        response.setIndicatorName(indicator.getIndicatorDesc()); // Using desc as name for now
        response.setParentIndicatorId(indicator.getParentIndicatorId());
        response.setWeightPercent(indicator.getWeightPercent());
        response.setSortOrder(indicator.getSortOrder());
        response.setStatus(indicator.getStatus() != null ? indicator.getStatus().toString() : null);
        response.setLevel(indicator.getLevel() != null ? indicator.getLevel().toString() : null);
        response.setProgress(indicator.getProgress());
        CurrentMonthIndicatorRoundState roundState = currentMonthRoundStateMap.get(indicator.getId());
        response.setReportProgress(roundState != null ? roundState.progress() : null);
        response.setHasCurrentMonthFill(roundState != null && roundState.hasCurrentMonthFill());
        response.setRemark(indicator.getRemark());
        response.setIndicatorType(indicator.getType());
        response.setCreatedAt(indicator.getCreatedAt());
        response.setUpdatedAt(indicator.getUpdatedAt());
        if (indicator.getOwnerOrg() != null) {
            response.setOwnerOrgId(indicator.getOwnerOrg().getId());
            response.setOwnerOrgName(indicator.getOwnerOrg().getName());
        }
        if (indicator.getTargetOrg() != null) {
            response.setTargetOrgId(indicator.getTargetOrg().getId());
            response.setTargetOrgName(indicator.getTargetOrg().getName());
        }
        return response;
    }

    private Map<Long, TaskMetaSnapshot> buildTaskMetaMap(List<Indicator> indicators) {
        if (indicators == null || indicators.isEmpty()) {
            return Map.of();
        }

        List<Long> taskIds = indicators.stream()
                .map(Indicator::getTaskId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new))
                .stream()
                .toList();

        if (taskIds.isEmpty()) {
            return Map.of();
        }

        List<Map<String, Object>> rows = namedParameterJdbcTemplate.queryForList(
                """
                SELECT t.task_id AS task_id,
                       t.name AS task_name,
                       t.task_type AS task_type,
                       p.cycle_id AS cycle_id,
                       c.year AS year
                FROM public.sys_task t
                LEFT JOIN public.plan p ON p.id = t.plan_id
                LEFT JOIN public.cycle c ON c.id = p.cycle_id
                WHERE t.task_id IN (:taskIds)
                """,
                new MapSqlParameterSource("taskIds", taskIds)
        );

        Map<Long, TaskMetaSnapshot> taskMetaMap = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Object taskIdValue = row.get("task_id");
            Object taskNameValue = row.get("task_name");
            Object taskTypeValue = row.get("task_type");
            Object cycleIdValue = row.get("cycle_id");
            Object yearValue = row.get("year");
            if (taskIdValue instanceof Number taskIdNumber) {
                taskMetaMap.put(
                        taskIdNumber.longValue(),
                        new TaskMetaSnapshot(
                                taskNameValue != null ? String.valueOf(taskNameValue) : null,
                                taskTypeValue != null ? String.valueOf(taskTypeValue) : null,
                                cycleIdValue instanceof Number cycleIdNumber ? cycleIdNumber.longValue() : null,
                                yearValue instanceof Number yearNumber ? yearNumber.intValue() : null
                        )
                );
            }
        }
        return taskMetaMap;
    }


    private Map<Long, String> buildTaskTypeMap(List<Indicator> indicators) {
        if (indicators == null || indicators.isEmpty()) {
            return Map.of();
        }

        List<Long> taskIds = indicators.stream()
                .map(Indicator::getTaskId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new))
                .stream()
                .toList();

        if (taskIds.isEmpty()) {
            return Map.of();
        }

        return jpaTaskRepository.findTaskNameTypesByIds(taskIds).stream()
                .filter(task -> task.getId() != null)
                .collect(Collectors.toMap(
                        task -> task.getId(),
                        task -> task.getTaskType() == null || task.getTaskType().isBlank() ? null : task.getTaskType(),
                        (left, right) -> left,
                        LinkedHashMap::new
                ));
    }

    private TaskFallbackSnapshot findTaskFallback(Long taskId) {
        if (taskId == null) {
            return null;
        }

        return jpaTaskRepository.findTaskNameTypesByIds(List.of(taskId)).stream()
                .findFirst()
                .map(task -> new TaskFallbackSnapshot(
                        task.getName(),
                        task.getTaskType() == null || task.getTaskType().isBlank() ? null : task.getTaskType()
                ))
                .orElse(null);
    }

    private record TaskFallbackSnapshot(String name, String taskType) {}

    private record TaskMetaSnapshot(String name, String taskType, Long cycleId, Integer year) {}

    private Map<Long, CurrentMonthIndicatorRoundState> buildCurrentMonthIndicatorRoundStateMap(List<Indicator> indicators) {
        List<Long> indicatorIds = extractIndicatorIds(indicators);
        if (indicatorIds.isEmpty()) {
            return Map.of();
        }

        String currentMonth = currentReportMonth();

        List<Map<String, Object>> rows = namedParameterJdbcTemplate.queryForList(
                """
                SELECT latest.indicator_id AS indicator_id,
                       latest.report_progress AS report_progress,
                       latest.report_status AS report_status
                FROM (
                    SELECT pri.indicator_id AS indicator_id,
                           pri.progress AS report_progress,
                           pr.status AS report_status,
                           ROW_NUMBER() OVER (
                               PARTITION BY pri.indicator_id
                               ORDER BY pr.created_at DESC, pr.id DESC
                           ) AS row_no
                    FROM public.plan_report_indicator pri
                    INNER JOIN public.plan_report pr ON pri.report_id = pr.id
                    WHERE pr.is_deleted = false
                      AND pr.report_month = :reportMonth
                      AND pri.indicator_id IN (:indicatorIds)
                ) latest
                WHERE latest.row_no = 1
                """,
                new MapSqlParameterSource()
                        .addValue("reportMonth", currentMonth)
                        .addValue("indicatorIds", indicatorIds)
        );

        Map<Long, CurrentMonthIndicatorRoundState> roundStateByIndicatorId = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Object indicatorIdValue = row.get("indicator_id");
            Object reportProgressValue = row.get("report_progress");
            Object reportStatusValue = row.get("report_status");
            if (!(indicatorIdValue instanceof Number indicatorIdNumber)) {
                continue;
            }
            String normalizedStatus = reportStatusValue == null
                    ? ""
                    : String.valueOf(reportStatusValue).trim().toUpperCase();
            boolean hasEditableCurrentRound = !normalizedStatus.isEmpty()
                    && !"APPROVED".equals(normalizedStatus)
                    && !"REJECTED".equals(normalizedStatus);
            Integer reportProgress = reportProgressValue instanceof Number reportProgressNumber
                    ? reportProgressNumber.intValue()
                    : null;
            roundStateByIndicatorId.put(
                    indicatorIdNumber.longValue(),
                    new CurrentMonthIndicatorRoundState(
                            hasEditableCurrentRound ? reportProgress : null,
                            hasEditableCurrentRound
                    )
            );
        }
        return roundStateByIndicatorId;
    }

    private List<Long> extractIndicatorIds(List<Indicator> indicators) {
        if (indicators == null || indicators.isEmpty()) {
            return List.of();
        }

        return indicators.stream()
                .map(Indicator::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new))
                .stream()
                .toList();
    }

    /**
     * 获取指标的最新填报进度
     * 从 plan_report_indicator 表中查询最新的填报进度
     *
     * @param indicatorId 指标ID
     * @return 最新填报进度，如果没有则返回 null
     */
    private Integer getLatestReportProgress(Long indicatorId) {
        if (indicatorId == null) {
            return null;
        }
        try {
            return jdbcTemplate.queryForObject(
                    """
                    SELECT pri.progress
                    FROM public.plan_report_indicator pri
                    INNER JOIN public.plan_report pr ON pri.report_id = pr.id
                    WHERE pri.indicator_id = ?
                    AND pr.is_deleted = false
                    ORDER BY pr.created_at DESC
                    LIMIT 1
                    """,
                    Integer.class,
                    indicatorId
            );
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 检查指标当前月份是否有填报数据
     * 判断依据：plan_report 表中当前月份是否有该指标关联的填报记录
     *
     * @param indicatorId 指标ID
     * @return true-有填报数据显示"编辑"，false-无数据显示"填报"
     */
    private Boolean hasCurrentMonthFill(Long indicatorId) {
        if (indicatorId == null) {
            return false;
        }
        try {
            String currentMonth = currentReportMonth();
            String latestStatus = jdbcTemplate.queryForObject(
                    """
                    SELECT pr.status
                    FROM public.plan_report_indicator pri
                    INNER JOIN public.plan_report pr ON pri.report_id = pr.id
                    WHERE pri.indicator_id = ?
                      AND pr.report_month = ?
                      AND pr.is_deleted = false
                    ORDER BY pr.created_at DESC, pr.id DESC
                    LIMIT 1
                    """,
                    String.class,
                    indicatorId,
                    currentMonth
            );
            String normalizedStatus = latestStatus == null ? "" : latestStatus.trim().toUpperCase();
            return !normalizedStatus.isEmpty()
                    && !"APPROVED".equals(normalizedStatus)
                    && !"REJECTED".equals(normalizedStatus);
        } catch (Exception e) {
            return false;
        }
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private String optionalIndicatorType(String... values) {
        String value = firstNonBlank(values);
        if (value == null) {
            return null;
        }
        if (!"定量".equals(value) && !"定性".equals(value)) {
            throw new IllegalArgumentException("指标类型必须是定量或定性");
        }
        return value;
    }

    private String requireIndicatorType(String... values) {
        String value = optionalIndicatorType(values);
        if (value == null) {
            throw new IllegalArgumentException("指标类型不能为空");
        }
        return value;
    }

    // ==================== Request/Response DTOs ====================

    // ==================== P5 指标异动 ====================

    // 2026-10-30：删除单条异动端点 POST /{id}/mutation。
    // 原因：该端点写 audit_log 时 batch_id 传 null，而审批通过后的快照落库
    // （StrategyWorkflowBusinessStatusAdapter.applyApprovedMutationValues）靠
    // `audit_log.batch_id = audit_instance.batch_id` 定位快照，JOIN 不上 →
    // 变更值永远不落库，且审批链仍显示 APPROVED，属静默丢数据。
    // 业务上异动本就按「整个计划统一攒改 → 顶部「发起异动」批量提交」走
    // （POST /indicators/mutations/batch，两侧 batch_id 对齐，落库正常），
    // 前端也从未暴露单条入口（openMutationDialogForField 无任何调用点）。
    // 保留并行端点只会让两条路径再次出现同类不一致，故整条移除。

    /**
     * 2026-10-20 用户定案：已下发计划新增指标后，立即为新建指标发起异动审批。
     * 前端新增行保存成功且当前计划已下发时调用。
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.web.bind.annotation.PostMapping("/{id}/mutation-for-create")
    @Operation(summary = "已下发计划新增指标后发起异动审批",
            description = "仅战略发展部；为新建指标打异动标记并启动 PLAN_MUTATION_STRATEGY")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<String>> initiateMutationForCreate(
            @PathVariable Long id,
            @AuthenticationPrincipal com.sism.shared.application.dto.CurrentUser currentUser) {
        Long operator = currentUser == null ? null : currentUser.getId();
        String instanceId = indicatorMutationService.initiateForCreatedIndicator(id, operator);
        return ResponseEntity.ok(ApiResponse.success("异动审批已发起", instanceId));
    }

    /**
     * 2026-10-21 用户定案：一次异动可同时调整多条指标——多条指标攒改与新增指标
     * 整批一次提交；后端先全部应用再统一校验权重合计，任一失败整批回滚。
     * item 结构：{id, create?, indicator_desc?, weight_percent?, remark?}
     *
     * <p><b>2026-11-14（新增行不落库改造）前端契约</b>：create 条目支持带完整创建字段的
     * 「前端内存草稿行」——{@code {create: true, indicatorDesc, weightPercent,
     * indicatorType, parentIndicatorId, taskId?, remark?}}（<b>无需 id</b>），后端在同一
     * 事务内创建指标落库 → 打 IN_MUTATION 标记 → 快照 audit_log → 批次闭合权重校验 →
     * 启动审批链；仅 {@code {id, create:true}} 的旧格式（行已落库）继续兼容，向后不炸。
     * 请求体为裸数组 {@code List<Map<String,Object>>}，条目多带字段自然透传，
     * 无 DTO 反序列化拦截（签名无需改动）。
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.web.bind.annotation.PostMapping("/mutations/batch")
    @Operation(summary = "批量发起指标异动",
            description = "仅战略发展部；多条指标攒改与新增指标整批提交，权重合计校验整批一次，任一失败整批回滚。"
                    + "create 条目可带完整创建字段（indicatorDesc/weightPercent/indicatorType/parentIndicatorId/taskId?/remark?，无需 id）"
                    + "——前端内存草稿行同事务落库并进入异动；仅 {id, create:true} 旧格式继续兼容")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<String>>> initiateMutationBatch(
            @org.springframework.web.bind.annotation.RequestBody
            java.util.List<java.util.Map<String, Object>> items,
            @AuthenticationPrincipal com.sism.shared.application.dto.CurrentUser currentUser) {
        Long operator = currentUser == null ? null : currentUser.getId();
        java.util.List<String> instanceIds = indicatorMutationService.initiateBatch(items, operator);
        return ResponseEntity.ok(ApiResponse.success("Success", instanceIds));
    }

    @org.springframework.web.bind.annotation.GetMapping("/mutation-approvals")
    @Operation(summary = "异动审批实例清单", description = "按组织查异动审批链（审批中心卡片数据源，含进行中与已完成）")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> mutationApprovals(
            @org.springframework.web.bind.annotation.RequestParam Long orgId) {
        return ResponseEntity.ok(ApiResponse.success(indicatorMutationService.listMutationApprovals(orgId)));
    }

    /**
     * 2026-10-30 用户定案（异动驳回后重报/取消闭环）：「退回待重报」异动链清单——
     * 填报人侧「取消异动」按钮可点性与「有被驳回异动」提示的数据源。
     * 只查驳回退回的活链（WITHDRAWN、completed_at 为空、存在退回提交步骤），
     * 不含审批中（IN_REVIEW）与已终结实例，审批中心异动卡口径不受影响。
     */
    @org.springframework.web.bind.annotation.GetMapping("/mutations/returned")
    @Operation(summary = "退回待重报异动链清单", description = "按组织查被驳回退回填报人的异动活链（取消异动按钮数据源）")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> returnedMutationChains(
            @org.springframework.web.bind.annotation.RequestParam Long orgId) {
        return ResponseEntity.ok(
                ApiResponse.success(indicatorMutationService.listReturnedMutationChains(orgId)));
    }

    /**
     * 2026-10-30 用户定案（异动驳回后重报/取消闭环）：「取消异动」终态动作。
     * 仅异动发起人可操作；把该实例所在批次的全部「退回待重报」异动实例一次
     * 置为 CANCELLED（completedAt=now），整链归入审批历史。权限、流程范围
     * （PLAN_MUTATION_STRATEGY）与状态校验在应用层/领域层完成。
     */
    @org.springframework.web.bind.annotation.PostMapping("/mutations/{instanceId}/cancel-returned")
    @Operation(summary = "取消异动（终结退回待重报的整批异动链）",
            description = "仅异动发起人；同批次全部退回待重报实例一次性置为 CANCELLED 并归入审批历史")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<Long>>> cancelReturnedMutation(
            @org.springframework.web.bind.annotation.PathVariable String instanceId,
            @AuthenticationPrincipal com.sism.shared.application.dto.CurrentUser currentUser) {
        Long operator = currentUser == null ? null : currentUser.getId();
        java.util.List<Long> cancelledIds = businessWorkflowApplicationService
                .cancelReturnedMutationBatch(instanceId, operator)
                .stream()
                .map(instance -> instance.getId())
                .toList();
        return ResponseEntity.ok(ApiResponse.success("已取消异动", cancelledIds));
    }

    /**
     * 2026-10-30 用户定案（异动撤回=退回填报人活链）：发起人在审批中的「撤回」
     * 退回填报人节点、链保持存活。仅异动发起人可操作；把该实例所在批次的全部
     * 在审异动实例一次性退回（实例 WITHDRAWN、completed_at 保持 NULL、追加
     * 退回提交步骤，形态与驳回退回填报人同构），不进审批历史。权限、流程范围
     * （PLAN_MUTATION_STRATEGY）与状态校验在应用层/领域层完成。之后可修改后
     * 重新发起（resume 复用同链），或「取消异动」终结归审批历史。
     */
    @org.springframework.web.bind.annotation.PostMapping("/mutations/{instanceId}/withdraw")
    @Operation(summary = "撤回异动（退回填报人节点，链保持存活）",
            description = "仅异动发起人；同批次全部在审异动实例一次性退回填报人（WITHDRAWN 且未完结），可修改后重新发起或取消异动终结")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<Long>>> withdrawMutation(
            @org.springframework.web.bind.annotation.PathVariable String instanceId,
            @AuthenticationPrincipal com.sism.shared.application.dto.CurrentUser currentUser) {
        Long operator = currentUser == null ? null : currentUser.getId();
        java.util.List<Long> withdrawnIds = businessWorkflowApplicationService
                .withdrawMutationBatchToRequester(instanceId, operator)
                .stream()
                .map(instance -> instance.getId())
                .toList();
        return ResponseEntity.ok(ApiResponse.success("已撤回异动", withdrawnIds));
    }

    @org.springframework.web.bind.annotation.GetMapping("/{id}/mutation-history")
    @Operation(summary = "指标异动历史", description = "该指标全部异动快照（已更改 N 次）")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> mutationHistory(
            @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(indicatorMutationService.history(id)));
    }

    /**
     * 2026-10-31 用户定案（重发 = 原地续链）：「发起异动」无本地草稿时按「上次提交的
     * 内容」原样重新发起该批异动审批；2026-10-31 二次定案（零新增行）：重发不再重建
     * 实例/快照——服务端原地续链（锁重建 + 退回步骤原地复活 + 本批快照行原地改写），
     * 数据库零新增行、batch_id 不变。
     * 请求体可选：{"items": [...]}（结构同 POST /mutations/batch 条目）传了即「改后
     * 重发」——本批既有 audit_log 行原地 UPDATE（before 保留首轮原值）并重跑权重闭合
     * 校验；缺省（或 items 为空）即「原样重发」，日志行一个字段都不动。
     */
    @org.springframework.web.bind.annotation.PostMapping("/mutations/{instanceId}/resubmit")
    @Operation(summary = "重新发起异动（原地续链，零新增行）",
            description = "仅异动发起人；缺省原样重发（退回步骤原地复活，不改任何日志行），"
                    + "可选携带 items 改后重发（本批快照行原地 UPDATE + 权重闭合校验）")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<String>>> resubmitMutation(
            @org.springframework.web.bind.annotation.PathVariable String instanceId,
            @org.springframework.web.bind.annotation.RequestBody(required = false)
            java.util.Map<String, Object> body,
            @AuthenticationPrincipal com.sism.shared.application.dto.CurrentUser currentUser) {
        Long operator = currentUser == null ? null : currentUser.getId();
        Long parsedInstanceId;
        try {
            parsedInstanceId = Long.valueOf(String.valueOf(instanceId).trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("异动实例 ID 必须为数字: " + instanceId);
        }
        // 可选 items：{"items": [...]}；缺省/为空 = 原样重发
        java.util.List<java.util.Map<String, Object>> items = null;
        if (body != null && body.get("items") instanceof java.util.List<?> rawItems) {
            items = rawItems.stream()
                    .filter(java.util.Map.class::isInstance)
                    .map(item -> (java.util.Map<String, Object>) item)
                    .toList();
        }
        var result = indicatorMutationService.resubmitBatch(parsedInstanceId, operator, items);
        return ResponseEntity.ok(ApiResponse.success(result.message(), result.instanceIds()));
    }

    @org.springframework.web.bind.annotation.GetMapping("/mutations/in-progress")
    @Operation(summary = "异动中指标清单", description = "看板异动汇总数据源")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> inMutation() {
        return ResponseEntity.ok(ApiResponse.success(indicatorMutationService.listInMutation()));
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class IndicatorResponse {
        private Long id;
        private Long taskId;
        private String taskName;
        private String taskType;
        private Integer year;
        private Long parentIndicatorId;
        private String indicatorName;
        private String indicatorCode;
        private String indicatorDesc;
        private Long cycleId;
        private Long ownerOrgId;
        private String ownerOrgName;
        private Long targetOrgId;
        private String targetOrgName;
        private String departmentName;
        private BigDecimal targetValue;
        private String unit;
        private String status;
        private String dimension;
        private BigDecimal weightPercent;
        private Integer sortOrder;
        private String level;
        private Integer progress;
        private Integer reportProgress;
        private Boolean hasCurrentMonthFill;
        private String remark;
        private String indicatorType;
        private java.time.LocalDateTime createdAt;
        private java.time.LocalDateTime updatedAt;
    }

    @Data
    public static class CreateIndicatorRequest {
        @Size(max = 255, message = "指标名称长度不能超过255个字符")
        private String indicatorName;

        @Size(max = 64, message = "指标编码长度不能超过64个字符")
        private String indicatorCode;

        @Size(max = 1000, message = "指标描述长度不能超过1000个字符")
        private String description;
        @Size(max = 1000, message = "指标描述长度不能超过1000个字符")
        private String indicatorDesc;
        @Size(max = 64, message = "指标类型长度不能超过64个字符")
        private String type;
        @Size(max = 64, message = "指标类型长度不能超过64个字符")
        private String indicatorType;
        @Size(max = 64, message = "指标类型长度不能超过64个字符")
        private String type1;
        @Positive(message = "任务ID必须为正数")
        private Long taskId;
        @Positive(message = "父指标ID必须为正数")
        private Long parentIndicatorId;
        @Positive(message = "责任组织ID必须为正数")
        private Long ownerOrgId;
        @Positive(message = "目标组织ID必须为正数")
        private Long targetOrgId;
        @DecimalMin(value = "0", message = "权重不能小于0")
        @DecimalMax(value = "100", message = "权重不能大于100")
        private BigDecimal weightPercent;
        @jakarta.validation.constraints.Min(value = 0, message = "排序值不能小于0")
        private Integer sortOrder;
        @Size(max = 500, message = "备注长度不能超过500个字符")
        private String remark;
        @jakarta.validation.constraints.Min(value = 0, message = "进度不能小于0")
        @jakarta.validation.constraints.Max(value = 100, message = "进度不能大于100")
        private Integer progress;

        @Positive(message = "周期ID必须为正数")
        private Long cycleId;

        @Positive(message = "部门ID必须为正数")
        private Long departmentId;

        @DecimalMin(value = "0", message = "Target value must be positive")
        @DecimalMax(value = "100", message = "Target value cannot exceed 100")
        private BigDecimal targetValue;

        @Size(max = 32, message = "单位长度不能超过32个字符")
        private String unit;
        @Size(max = 64, message = "维度长度不能超过64个字符")
        private String dimension; // FINANCIAL, OPERATION, etc.
    }

    @Data
    public static class RejectRequest {
        @Size(max = 500, message = "驳回原因长度不能超过500个字符")
        private String reason;
    }

    @Data
    public static class UpdateIndicatorRequest {
        @Size(max = 255, message = "指标名称长度不能超过255个字符")
        private String indicatorName;
        @Size(max = 1000, message = "指标描述长度不能超过1000个字符")
        private String indicatorDesc;
        @Positive(message = "任务ID必须为正数")
        private Long taskId;
        @Positive(message = "责任组织ID必须为正数")
        private Long ownerOrgId;
        @Positive(message = "目标组织ID必须为正数")
        private Long targetOrgId;
        @DecimalMin(value = "0", message = "权重不能小于0")
        @DecimalMax(value = "100", message = "权重不能大于100")
        private BigDecimal weightPercent;
        @jakarta.validation.constraints.Min(value = 0, message = "进度不能小于0")
        @jakarta.validation.constraints.Max(value = 100, message = "进度不能大于100")
        private Integer progress;
        @jakarta.validation.constraints.Min(value = 0, message = "排序值不能小于0")
        private Integer sortOrder;
        @Size(max = 500, message = "备注长度不能超过500个字符")
        private String remark;
    }

    @Data
    public static class DistributeIndicatorRequest {
        private Long targetOrgId;
        private List<Long> targetOrgIds;
        private String customDesc;
        private String message;
        private String deadline;
        private Long actorUserId;
    }

    @Data
    public static class WithdrawRequest {
        private String reason;
    }

    @Data
    public static class TerminateRequest {
        @Size(max = 500, message = "终止原因长度不能超过500个字符")
        private String reason;
    }

    @Data
    public static class BatchWithdrawRequest {
        private Long ownerOrgId;
        private Long targetOrgId;
        private String reason;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BatchWithdrawResponse {
        private int totalCount;
        private int successCount;
        private int failedCount;
        private List<Long> withdrawnIndicatorIds;
        private List<String> errors;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DistributionEligibilityResponse {
        private boolean eligible;
        private String reason;
        private List<DistributionTargetOrgResponse> availableTargetOrgs;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DistributionTargetOrgResponse {
        private Long orgId;
        private String orgName;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReminderRequest {
        @Size(max = 500, message = "催办原因长度不能超过500个字符")
        private String reason;
        @NotBlank(message = "催办来源不能为空")
        @Size(max = 32, message = "催办来源长度不能超过32个字符")
        private String source = "DASHBOARD";
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReminderStatusQueryRequest {
        @NotEmpty(message = "indicatorIds不能为空")
        private List<@Positive(message = "指标ID必须为正数") Long> indicatorIds;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReminderStatusResponse {
        private Long indicatorId;
        private boolean canRemind;
        private LocalDateTime lastRemindedAt;
        private long remindCount;
        private LocalDateTime cooldownUntil;
    }

}
