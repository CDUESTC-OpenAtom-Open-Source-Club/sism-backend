package com.sism.task.interfaces.rest;

import com.sism.shared.application.dto.CurrentUser;
import com.sism.common.PageResult;
import com.sism.task.application.TaskApplicationService;
import com.sism.task.application.dto.CreateTaskRequest;
import com.sism.task.application.dto.TaskResponse;
import com.sism.task.domain.task.TaskType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TaskControllerTest {

    @Mock
    private TaskApplicationService taskApplicationService;

    @Mock
    private com.sism.task.application.TaskMutationHistoryService taskMutationHistoryService;

    @Mock
    private com.sism.organization.application.OrgReadScopeResolver orgReadScopeResolver;

    /** 2026-12-10（年度开放兜底校验）：目标年反查 mock，未 stub 时返回 null → 放行兜底 */
    @Mock
    private com.sism.shared.infrastructure.year.CycleYearResolver cycleYearResolver;

    @InjectMocks
    private TaskController taskController;

    @Test
    void getAllTasksShouldFilterByCurrentUserOrg() {
        Authentication authentication = authentication(11L, 35L, "ROLE_USER");

        TaskResponse allowed = taskResponse(1L, 35L, 35L);
        TaskResponse createdByOrg = taskResponse(2L, 99L, 35L);

        // 2026-12-09（超管组织全量读）：非 admin 组织维持按归属组织过滤（显式断言行为不变）
        when(orgReadScopeResolver.isFullReadOrg(35L)).thenReturn(false);
        when(taskApplicationService.getAccessibleTasksByOrgId(35L)).thenReturn(List.of(allowed, createdByOrg));

        var response = taskController.getAllTasks(authentication);

        assertEquals(2, response.getBody().getData().size());
        assertEquals(1L, response.getBody().getData().get(0).getId());
        assertEquals(2L, response.getBody().getData().get(1).getId());
        verify(taskApplicationService).getAccessibleTasksByOrgId(35L);
        verify(taskApplicationService, never()).getAllTasks();
    }

    @Test
    void getAllTasksShouldReturnAllForAdminOrgMember() {
        // 2026-12-09（超管组织全量读）：admin（校级）组织成员（如超管组织 1000）读全量，
        // 不按归属组织收窄——角色码只有 ROLE_USER，全量口径完全由组织类型驱动。
        Authentication authentication = authentication(11L, 1000L, "ROLE_USER");
        when(orgReadScopeResolver.isFullReadOrg(1000L)).thenReturn(true);
        when(taskApplicationService.getAllTasks()).thenReturn(List.of(
                taskResponse(1L, 35L, 35L),
                taskResponse(2L, 99L, 99L)
        ));

        var response = taskController.getAllTasks(authentication);

        assertEquals(2, response.getBody().getData().size());
        verify(taskApplicationService).getAllTasks();
        verify(taskApplicationService, never()).getAccessibleTasksByOrgId(any());
    }

    @Test
    void searchTasksShouldNotNarrowByOrgForAdminOrgMember() {
        // 2026-12-09（超管组织全量读）：admin 组织成员搜索任务时 accessibleOrgId 传 null（不收窄）
        Authentication authentication = authentication(11L, 1000L, "ROLE_USER");
        when(orgReadScopeResolver.isFullReadOrg(1000L)).thenReturn(true);
        PageResult<TaskResponse> pageResult = PageResult.of(List.of(taskResponse(1L, 35L, 35L)), 1, 0, 10);
        when(taskApplicationService.searchTasks(any(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(pageResult);

        var response = taskController.searchTasks(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "任务",
                0,
                10,
                authentication);

        assertEquals(1L, response.getBody().getData().getTotal());
        verify(taskApplicationService).searchTasks(any(), org.mockito.ArgumentMatchers.isNull());
        verify(orgReadScopeResolver).isFullReadOrg(1000L);
    }

    @Test
    void getTasksByPlanIdShouldNotFilterForAdminOrgMember() {
        // 2026-12-09（超管组织全量读）：by-plan 列表对 admin 组织成员不按归属组织过滤
        Authentication authentication = authentication(11L, 1000L, "ROLE_USER");
        when(orgReadScopeResolver.isFullReadOrg(1000L)).thenReturn(true);
        when(taskApplicationService.getTasksByPlanId(100L)).thenReturn(List.of(
                taskResponse(1L, 35L, 35L),
                taskResponse(2L, 99L, 99L)
        ));

        var response = taskController.getTasksByPlanId(100L, authentication);

        assertEquals(2, response.getBody().getData().size());
        verify(taskApplicationService).getTasksByPlanId(100L);
    }

    @Test
    void createTaskShouldRejectForeignOrgForNonAdmin() {
        Authentication authentication = authentication(11L, 35L, "ROLE_STRATEGY_DEPT");

        CreateTaskRequest request = new CreateTaskRequest();
        request.setName("测试任务");
        request.setTaskType(TaskType.BASIC);
        request.setPlanId(100L);
        request.setCycleId(200L);
        request.setOrgId(99L);
        request.setCreatedByOrgId(35L);

        when(taskApplicationService.createTask(eq(request), any(CurrentUser.class), eq(false)))
                .thenThrow(new RuntimeException("无权操作该组织下的任务"));

        assertThrows(RuntimeException.class, () -> taskController.createTask(request, authentication));
        verify(taskApplicationService).createTask(eq(request), any(CurrentUser.class), eq(false));
    }

    @Test
    void searchTasksShouldPassCurrentOrgForNonAdmin() {
        Authentication authentication = authentication(11L, 35L, "ROLE_USER");

        PageResult<TaskResponse> pageResult = PageResult.of(List.of(taskResponse(1L, 35L, 35L)), 1, 0, 10);
        when(taskApplicationService.searchTasks(any(), eq(35L))).thenReturn(pageResult);

        var response = taskController.searchTasks(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "任务",
                0,
                10,
                authentication);

        assertEquals(1L, response.getBody().getData().getTotal());
        assertEquals(1, response.getBody().getData().getItems().size());
        verify(taskApplicationService).searchTasks(any(), eq(35L));
    }

    @Test
    void getTasksByOrgIdShouldFilterByCurrentUserOrg() {
        Authentication authentication = authentication(11L, 35L, "ROLE_USER");
        when(taskApplicationService.getTasksByOrgId(99L)).thenReturn(List.of(
                taskResponse(1L, 35L, 99L),
                taskResponse(2L, 99L, 99L)
        ));

        var response = taskController.getTasksByOrgId(99L, authentication);

        assertEquals(1, response.getBody().getData().size());
        assertEquals(1L, response.getBody().getData().get(0).getId());
        verify(taskApplicationService).getTasksByOrgId(99L);
    }

    @Test
    void searchTasksShouldRejectUnsupportedTaskType() {
        Authentication authentication = authentication(11L, 35L, "ROLE_USER");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                taskController.searchTasks(
                        null,
                        null,
                        null,
                        null,
                        "mystery",
                        null,
                        null,
                        null,
                        0,
                        10,
                        authentication)
        );

        assertTrue(error.getMessage().contains("不支持的任务类型"));
        verify(taskApplicationService, never()).searchTasks(any(), any());
    }

    // ==================== 2026-12-10（年度开放兜底校验）创建任务 ====================

    /** 当前自然年 / 下一年由系统日期推导，测试不依赖运行时刻 */
    private static int currentYear() {
        return java.time.LocalDate.now().getYear();
    }

    private CreateTaskRequest createTaskRequest() {
        CreateTaskRequest request = new CreateTaskRequest();
        request.setName("提前下发任务");
        request.setTaskType(TaskType.BASIC);
        request.setPlanId(100L);
        request.setCycleId(200L);
        request.setOrgId(99L);
        request.setCreatedByOrgId(35L);
        return request;
    }

    @Test
    void createTaskShouldRejectFutureYearForNonStrategyDeptUser() {
        CreateTaskRequest request = createTaskRequest();
        when(cycleYearResolver.resolveByPlanId(100L)).thenReturn(currentYear() + 1);

        assertThrows(
                com.sism.exception.BusinessConflictException.class,
                () -> taskController.createTask(request, authentication(11L, 35L, "ROLE_REPORTER")));

        verify(taskApplicationService, never()).createTask(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void createTaskShouldAllowFutureYearForStrategyDeptHead() {
        CreateTaskRequest request = createTaskRequest();
        when(cycleYearResolver.resolveByPlanId(100L)).thenReturn(currentYear() + 1);
        when(taskApplicationService.createTask(eq(request), any(), eq(true)))
                .thenReturn(taskResponse(1L, 99L, 35L));

        var response = taskController.createTask(request, authentication(11L, 35L, "ROLE_STRATEGY_DEPT_HEAD"));

        assertEquals(200, response.getStatusCode().value());
        verify(taskApplicationService).createTask(eq(request), any(), eq(true));
    }

    @Test
    void createTaskShouldAllowCurrentYearForNonStrategyDeptUser() {
        CreateTaskRequest request = createTaskRequest();
        when(cycleYearResolver.resolveByPlanId(100L)).thenReturn(currentYear());
        when(taskApplicationService.createTask(eq(request), any(CurrentUser.class), eq(false)))
                .thenReturn(taskResponse(1L, 99L, 35L));

        var response = taskController.createTask(request, authentication(11L, 35L, "ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(taskApplicationService).createTask(eq(request), any(CurrentUser.class), eq(false));
    }

    @Test
    void createTaskShouldAllowWhenTargetYearUnresolvable() {
        CreateTaskRequest request = createTaskRequest();
        // 不 stub resolver → 返回 null（解析不到）→ 放行兜底
        when(taskApplicationService.createTask(eq(request), any(CurrentUser.class), eq(false)))
                .thenReturn(taskResponse(1L, 99L, 35L));

        var response = taskController.createTask(request, authentication(11L, 35L, "ROLE_REPORTER"));

        assertEquals(200, response.getStatusCode().value());
        verify(cycleYearResolver).resolveByPlanId(100L);
        verify(taskApplicationService).createTask(eq(request), any(CurrentUser.class), eq(false));
    }

    private Authentication authentication(Long userId, Long orgId, String authority) {
        CurrentUser currentUser = new CurrentUser(
                userId,
                String.valueOf(userId),
                "User-" + userId,
                "user@example.com",
                orgId,
                List.of(new SimpleGrantedAuthority(authority))
        );
        return UsernamePasswordAuthenticationToken.authenticated(
                currentUser,
                null,
                currentUser.getAuthorities()
        );
    }

    private TaskResponse taskResponse(Long id, Long orgId, Long createdByOrgId) {
        TaskResponse response = new TaskResponse();
        response.setId(id);
        response.setName("任务-" + id);
        response.setOrgId(orgId);
        response.setCreatedByOrgId(createdByOrgId);
        response.setPlanStatus("DRAFT");
        response.setTaskStatus("DRAFT");
        return response;
    }
}
