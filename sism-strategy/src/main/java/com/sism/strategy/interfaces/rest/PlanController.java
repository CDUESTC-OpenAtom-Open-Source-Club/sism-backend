package com.sism.strategy.interfaces.rest;

import com.sism.common.ApiResponse;
import com.sism.common.PageResult;
import com.sism.shared.application.dto.CurrentUser;
import com.sism.strategy.application.PlanApplicationService;
import com.sism.strategy.application.StrategyApplicationService;
import com.sism.strategy.interfaces.dto.PlanResponse;
import com.sism.strategy.interfaces.dto.SubmitPlanApprovalRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Primary planning entrypoint for plan operations.
 */
@RestController("strategyPlanController")
@RequestMapping("/api/v1/plans")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
@Tag(name = "规划管理", description = "战略侧规划主要接口。这是规划的权威入口点。")
public class PlanController {

    private static final String PLAN_WRITE_ACCESS =
            "hasAnyRole('REPORTER','STRATEGY_DEPT_HEAD','VICE_PRESIDENT')";
    private static final String PLAN_APPROVAL_ACCESS =
            "hasAnyRole('APPROVER','STRATEGY_DEPT_HEAD','VICE_PRESIDENT')";

    private final PlanApplicationService planApplicationService;
    private final StrategyApplicationService strategyApplicationService;
    /**
     * 2026-12-10（年度开放兜底校验）：创建类写端点的目标年反查（只读）。
     * 只接创建规划入口；更新 / 发布 / 归档 / 审批 / 撤回 / 删除属于编辑或流程类
     * 动作（数据已由创建入口把关），一律不接。
     */
    private final com.sism.shared.infrastructure.year.CycleYearResolver cycleYearResolver;

    @GetMapping
    @Operation(summary = "分页获取所有规划", description = "战略侧规划查询的主要入口点。")
    public ResponseEntity<ApiResponse<PageResult<PlanResponse>>> listPlans(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) String status) {
        Page<PlanResponse> resultPage = planApplicationService.getPlans(page, size, year, status);
        PageResult<PlanResponse> pageResult = PageResult.of(
                resultPage.getContent(),
                (int) resultPage.getTotalElements(),
                page,
                size
        );
        return ResponseEntity.ok(ApiResponse.success(pageResult));
    }

    @GetMapping("/{id:[0-9]+}")
    @Operation(summary = "根据ID获取规划")
    public ResponseEntity<ApiResponse<PlanResponse>> getPlanById(@PathVariable Long id) {
        return planApplicationService.getPlanById(id)
                .map(plan -> ResponseEntity.ok(ApiResponse.success(plan)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/cycle/{cycleId}")
    @Operation(summary = "根据考核周期ID获取规划")
    public ResponseEntity<ApiResponse<java.util.List<PlanResponse>>> getPlansByCycle(@PathVariable Long cycleId) {
        java.util.List<PlanResponse> plans = planApplicationService.getPlansByCycle(cycleId);
        return ResponseEntity.ok(ApiResponse.success(plans));
    }

    @PostMapping
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "创建新规划", description = "战略侧创建规划批次的主要入口点。")
    public ResponseEntity<ApiResponse<PlanResponse>> createPlan(
            @Valid @RequestBody com.sism.strategy.interfaces.dto.CreatePlanRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        // 2026-12-10（年度开放兜底校验）：创建规划是「创建新的未来年数据」入口——
        // 非战略发展部账号不能绕过前端年份门禁直建未来年规划；目标年按 cycleId 反查。
        // 更新（PUT）/发布/审批/撤回等编辑既有数据的端点不接此守卫：
        // 战略部提前下发的未来年规划，职能部门照常走流程，不受影响。
        assertYearOpenForCreate(currentUser, request.getCycleId());
        PlanResponse response = planApplicationService.createPlan(request);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PutMapping("/{id}")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "更新规划")
    public ResponseEntity<ApiResponse<PlanResponse>> updatePlan(
            @PathVariable Long id,
            @Valid @RequestBody com.sism.strategy.interfaces.dto.UpdatePlanRequest request) {
        PlanResponse response = planApplicationService.updatePlan(id, request);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('STRATEGY_DEPT_HEAD','VICE_PRESIDENT')")
    @Operation(summary = "删除规划")
    public ResponseEntity<ApiResponse<Void>> deletePlan(@PathVariable Long id) {
        planApplicationService.deletePlan(id);
        return ResponseEntity.ok(ApiResponse.success());
    }

    @PostMapping("/{id}/publish")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "发布规划")
    public ResponseEntity<ApiResponse<PlanResponse>> publishPlan(@PathVariable Long id) {
        PlanResponse response = planApplicationService.publishPlan(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/{id}/archive")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "归档规划")
    public ResponseEntity<ApiResponse<PlanResponse>> archivePlan(@PathVariable Long id) {
        PlanResponse response = planApplicationService.archivePlan(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "提交规划审批")
    public ResponseEntity<ApiResponse<PlanResponse>> submitPlanForApproval(
            @PathVariable Long id,
            @Valid @RequestBody SubmitPlanApprovalRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        PlanResponse response = planApplicationService.submitPlanForApproval(
                id,
                request,
                currentUser.getId(),
                currentUser.getOrgId());
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/{id}/submit-dispatch")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "提交规划分发审批")
    public ResponseEntity<ApiResponse<PlanResponse>> submitPlanForDispatchApproval(
            @PathVariable Long id,
            @Valid @RequestBody SubmitPlanApprovalRequest request,
            @AuthenticationPrincipal CurrentUser currentUser) {
        return submitPlanForApproval(id, request, currentUser);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize(PLAN_APPROVAL_ACCESS)
    @Operation(summary = "审批通过规划")
    public ResponseEntity<ApiResponse<PlanResponse>> approvePlan(@PathVariable Long id) {
        PlanResponse response = planApplicationService.approvePlan(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize(PLAN_APPROVAL_ACCESS)
    @Operation(summary = "拒绝规划")
    public ResponseEntity<ApiResponse<PlanResponse>> rejectPlan(@PathVariable Long id) {
        PlanResponse response = planApplicationService.rejectPlan(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/{id}/withdraw")
    @PreAuthorize(PLAN_WRITE_ACCESS)
    @Operation(summary = "撤回规划至草稿")
    public ResponseEntity<ApiResponse<PlanResponse>> withdrawPlan(@PathVariable Long id) {
        PlanResponse response = planApplicationService.withdrawPlan(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @GetMapping("/{id:[0-9]+}/details")
    @Operation(summary = "获取规划详情(含指标和里程碑)")
    public ResponseEntity<ApiResponse<PlanApplicationService.PlanDetailsResponse>> getPlanDetails(@PathVariable Long id) {
        PlanApplicationService.PlanDetailsResponse response = planApplicationService.getPlanDetails(id);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @GetMapping("/task/{taskId}")
    @Operation(summary = "根据任务ID获取规划")
    public ResponseEntity<ApiResponse<PlanResponse>> getPlanByTaskId(@PathVariable Long taskId) {
        // 通过 taskId 查找关联的 plan
        return planApplicationService.getPlanByTaskId(taskId)
                .map(plan -> ResponseEntity.ok(ApiResponse.success(plan)))
                .orElse(ResponseEntity.ok(ApiResponse.error(404, "Plan not found for task: " + taskId)));
    }

    /**
     * 2026-12-10（年度开放兜底校验）：创建规划的目标年判定。
     * 目标年 {@code <=} 当前自然年放行；未来年仅战略发展部角色放行；cycleId 反查不到
     * （含周期不存在 / 反查异常）放行，交给既有业务校验。角色集合取登录态 authorities。
     */
    private void assertYearOpenForCreate(CurrentUser currentUser, Long cycleId) {
        com.sism.shared.domain.year.YearOpenGuard.assertYearOpen(
                cycleYearResolver.resolveByCycleId(cycleId),
                com.sism.shared.domain.year.YearOpenGuard.roleCodes(currentUser));
    }
}
