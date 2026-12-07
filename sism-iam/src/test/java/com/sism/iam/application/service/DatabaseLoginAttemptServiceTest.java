package com.sism.iam.application.service;

import com.sism.iam.application.LoginLockoutEvent;
import com.sism.shared.domain.exception.AuthenticationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 等保批次3a：登录失败锁定落库版单元测试。
 * 覆盖：失败计数落库与 LOGIN_LOCKOUT 事件、锁定拦截、到期懒恢复、成功清零、
 * 账号不存在的内存兜底（含兜底锁定与解除）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DatabaseLoginAttemptService Tests")
class DatabaseLoginAttemptServiceTest {

    private static final String SELECT_SQL =
            "SELECT failed_login_attempts, locked_until FROM sys_user WHERE lower(username) = ?";
    private static final String RESET_SQL_FRAGMENT = "failed_login_attempts = 0, locked_until = NULL";

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private PlatformTransactionManager transactionManager;

    private DatabaseLoginAttemptService service;

    @BeforeEach
    void setUp() {
        service = new DatabaseLoginAttemptService(jdbcTemplate, eventPublisher, transactionManager);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "maxFailures", 5);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lockDurationSeconds", 900L);
        // 默认 DB 查不到账号（unknown-account 路径）；具体用例按需覆盖
        lenient().when(jdbcTemplate.queryForList(eq(SELECT_SQL), any(Object[].class)))
                .thenReturn(List.of());
    }

    private void stubDbRow(String username, Timestamp lockedUntil) {
        Map<String, Object> row = new HashMap<>();
        row.put("failed_login_attempts", 5);
        row.put("locked_until", lockedUntil);
        when(jdbcTemplate.queryForList(eq(SELECT_SQL), any(Object[].class)))
                .thenReturn(List.of(row));
    }

    private void stubDbFailureResult(int newFailures) {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), any(Object[].class)))
                .thenReturn(List.of(newFailures));
    }

    @Test
    @DisplayName("recordFailure reaching threshold should publish LOGIN_LOCKOUT event with DB counter")
    void recordFailureAtThresholdShouldPublishLockoutEvent() {
        stubDbFailureResult(5);

        service.recordFailure("Alice", "global");

        ArgumentCaptor<LoginLockoutEvent> captor = ArgumentCaptor.forClass(LoginLockoutEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals("Alice", captor.getValue().username());
        assertEquals(5, captor.getValue().failures());
        assertEquals(900L, captor.getValue().lockDurationSeconds());
    }

    @Test
    @DisplayName("recordFailure below threshold should not publish lockout event")
    void recordFailureBelowThresholdShouldNotPublishEvent() {
        stubDbFailureResult(3);

        service.recordFailure("Alice", "global");

        verify(eventPublisher, never()).publishEvent(any(LoginLockoutEvent.class));
    }

    @Test
    @DisplayName("assertNotBlocked should reject with USER_LOCKED while lock is active")
    void assertNotBlockedShouldRejectWhileLocked() {
        stubDbRow("alice", Timestamp.from(Instant.now().plusSeconds(600)));

        AuthenticationException ex = assertThrows(AuthenticationException.class,
                () -> service.assertNotBlocked("alice", "global"));

        assertEquals("USER_LOCKED", ex.getCode());
        assertTrue(ex.getMessage().contains("登录失败次数过多"));
        assertTrue(ex.getMessage().contains("秒后重试"));
        // 锁定期间不做恢复写
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("assertNotBlocked should lazily clear expired lock and allow login")
    void assertNotBlockedShouldClearExpiredLock() {
        stubDbRow("alice", Timestamp.from(Instant.now().minusSeconds(10)));

        assertDoesNotThrow(() -> service.assertNotBlocked("alice", "global"));

        verify(jdbcTemplate).update(contains(RESET_SQL_FRAGMENT), any(Object[].class));
    }

    @Test
    @DisplayName("assertNotBlocked should pass through when account has clean state")
    void assertNotBlockedShouldPassCleanState() {
        stubDbRow("alice", null);

        assertDoesNotThrow(() -> service.assertNotBlocked("alice", "global"));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("recordSuccess should reset DB counter")
    void recordSuccessShouldResetDbCounter() {
        assertDoesNotThrow(() -> service.recordSuccess("alice", "global"));

        verify(jdbcTemplate).update(contains(RESET_SQL_FRAGMENT), any(Object[].class));
    }

    @Test
    @DisplayName("unknown account failures should lock via in-memory fallback and unlock after success")
    void unknownAccountShouldLockInMemoryAndRecover() {
        stubDbFailureResultForEmpty();

        for (int i = 0; i < 5; i++) {
            service.recordFailure("ghost", "global");
        }
        // 锁定触发那一刻恰好发一次 LOGIN_LOCKOUT 事件
        verify(eventPublisher, times(1)).publishEvent(any(LoginLockoutEvent.class));
        assertThrows(AuthenticationException.class, () -> service.assertNotBlocked("ghost", "global"));

        service.recordSuccess("ghost", "global");
        assertDoesNotThrow(() -> service.assertNotBlocked("ghost", "global"));
    }

    private void stubDbFailureResultForEmpty() {
        when(jdbcTemplate.queryForList(anyString(), eq(Integer.class), any(Object[].class)))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("recordFailure with blank username should not touch DB")
    void recordFailureBlankUsernameShouldNoOp() {
        service.recordFailure("", "global");
        service.recordFailure(null, "global");

        verify(jdbcTemplate, never()).queryForList(anyString(), eq(Integer.class), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @DisplayName("lock check should normalize username case and whitespace")
    void lockShouldNormalizeUsernameCase() {
        stubDbRow("alice", Timestamp.from(Instant.now().plusSeconds(600)));

        assertThrows(AuthenticationException.class, () -> service.assertNotBlocked("  ALICE  ", "global"));
    }

    @Test
    @DisplayName("lock message should report remaining seconds")
    void lockMessageShouldReportRemainingSeconds() {
        stubDbRow("alice", Timestamp.from(Instant.now().plusSeconds(120)));

        AuthenticationException ex = assertThrows(AuthenticationException.class,
                () -> service.assertNotBlocked("alice", "global"));
        assertTrue(ex.getMessage().matches(".*(1[01][0-9]|120) 秒后重试.*"));
    }

    @Test
    @DisplayName("successful login should clear unknown-account memory lock from previous failures")
    void recordSuccessShouldClearMemoryLock() {
        stubDbFailureResultForEmpty();
        for (int i = 0; i < 5; i++) {
            service.recordFailure("ghost", "global");
        }
        assertThrows(AuthenticationException.class, () -> service.assertNotBlocked("ghost", "global"));

        service.recordSuccess("ghost", "global");
        assertDoesNotThrow(() -> service.assertNotBlocked("ghost", "global"));
    }
}
