package com.sism.iam.application.service;

import com.sism.iam.application.LoginLockoutEvent;
import com.sism.shared.domain.exception.AuthenticationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败锁定服务（2026-12-07 等保批次3a：落库版，替代内存版）。
 *
 * <p>失败计数与锁定时间落在 sys_user.failed_login_attempts / locked_until（V110），
 * 以 DB 为准：多实例共享锁定状态，应用重启不再清零。阈值与锁定时长沿用
 * auth.login.max-failures / auth.login.lock-duration-seconds 配置。
 *
 * <p>锁定触发仍走 Spring 事件（{@link LoginLockoutEvent}），由 LoginAuditListener
 * 落 audit_log（LOGIN_LOCKOUT），事件链路与批次1保持不变。
 *
 * <p>事务策略：本服务可能在登录的 readOnly 事务内被调用，所有写操作统一
 * PROPAGATION_REQUIRES_NEW 独立提交——失败计数/锁定不能随登录事务回滚而丢失。
 *
 * <p>账号不存在（DB 无行可写）的失败尝试退回进程内 Map 兜底，语义与内存版一致；
 * 该状态仍随重启丢失，属可接受残留（无行即无账号，无持久化目标）。
 */
@Service
public class DatabaseLoginAttemptService implements LoginAttemptService {

    private final JdbcTemplate jdbcTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate requiresNewTemplate;

    /** 账号不存在时的内存兜底（有行账号一律走 DB）。 */
    private final Map<String, AttemptState> unknownAccountAttempts = new ConcurrentHashMap<>();

    @Value("${auth.login.max-failures:5}")
    private int maxFailures;

    @Value("${auth.login.lock-duration-seconds:900}")
    private long lockDurationSeconds;

    public DatabaseLoginAttemptService(JdbcTemplate jdbcTemplate,
                                       ApplicationEventPublisher eventPublisher,
                                       PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.eventPublisher = eventPublisher;
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewTemplate = template;
    }

    @Override
    public void assertNotBlocked(String username, String clientKey) {
        String normalizedUsername = normalizeUsername(username);
        if (normalizedUsername.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT failed_login_attempts, locked_until FROM sys_user WHERE lower(username) = ?",
                normalizedUsername);
        if (rows.isEmpty()) {
            assertUnknownAccountNotBlocked(normalizedUsername, clientKey);
            return;
        }

        Timestamp lockedUntil = (Timestamp) rows.get(0).get("locked_until");
        if (lockedUntil == null) {
            return;
        }
        Instant lockEnd = lockedUntil.toInstant();
        if (lockEnd.isAfter(Instant.now())) {
            long remainingSeconds = Duration.between(Instant.now(), lockEnd).toSeconds();
            throw new AuthenticationException(
                    "USER_LOCKED",
                    "登录失败次数过多，请在 " + Math.max(remainingSeconds, 1) + " 秒后重试"
            );
        }
        // 锁定已到期：懒恢复（清零计数），下次失败从 1 起算
        requiresNewTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                "UPDATE sys_user SET failed_login_attempts = 0, locked_until = NULL "
                        + "WHERE lower(username) = ? AND locked_until IS NOT NULL AND locked_until <= ?",
                normalizedUsername, now));
    }

    @Override
    public void recordFailure(String username, String clientKey) {
        String normalizedUsername = normalizeUsername(username);
        if (normalizedUsername.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime lockUntil = now.plusSeconds(Math.max(lockDurationSeconds, 1));
        // 单条 UPDATE 原子完成「锁已到期则计数清零后 +1，否则累加；达阈值写 locked_until」，
        // RETURNING 新计数：等于阈值即锁定触发那一刻（此前状态必然未锁——锁内请求
        // 在 assertNotBlocked 已被拦截，锁到期后计数会先清零），据此发 LOGIN_LOCKOUT 审计事件。
        List<Integer> updated = requiresNewTemplate.execute(status -> jdbcTemplate.queryForList(
                "UPDATE sys_user SET "
                        + "failed_login_attempts = CASE WHEN locked_until IS NOT NULL AND locked_until <= ? "
                        + "  THEN 0 ELSE COALESCE(failed_login_attempts, 0) END + 1, "
                        + "locked_until = CASE WHEN (CASE WHEN locked_until IS NOT NULL AND locked_until <= ? "
                        + "  THEN 0 ELSE COALESCE(failed_login_attempts, 0) END + 1) >= ? "
                        + "  THEN ? ELSE locked_until END "
                        + "WHERE lower(username) = ? "
                        + "RETURNING failed_login_attempts",
                Integer.class, now, now, Math.max(maxFailures, 1), lockUntil, normalizedUsername));

        if (updated != null && !updated.isEmpty()) {
            int newFailures = updated.get(0);
            if (newFailures >= Math.max(maxFailures, 1)) {
                eventPublisher.publishEvent(new LoginLockoutEvent(
                        username, newFailures, Math.max(lockDurationSeconds, 1)));
            }
            return;
        }

        // 无行可写：账号不存在，走内存兜底（语义与批次1内存版一致）
        recordUnknownAccountFailure(normalizedUsername, clientKey, now);
    }

    @Override
    public void recordSuccess(String username, String clientKey) {
        String normalizedUsername = normalizeUsername(username);
        if (normalizedUsername.isEmpty()) {
            return;
        }
        unknownAccountAttempts.remove(buildKey(normalizedUsername, clientKey));
        requiresNewTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                "UPDATE sys_user SET failed_login_attempts = 0, locked_until = NULL WHERE lower(username) = ?",
                normalizedUsername));
    }

    // ==================== 账号不存在的内存兜底 ====================

    private void assertUnknownAccountNotBlocked(String normalizedUsername, String clientKey) {
        Instant now = Instant.now();
        AttemptState state = unknownAccountAttempts.get(buildKey(normalizedUsername, clientKey));
        if (state == null) {
            return;
        }
        if (state.lockedUntil() != null && state.lockedUntil().isAfter(now)) {
            long remainingSeconds = Duration.between(now, state.lockedUntil()).toSeconds();
            throw new AuthenticationException(
                    "USER_LOCKED",
                    "登录失败次数过多，请在 " + Math.max(remainingSeconds, 1) + " 秒后重试"
            );
        }
        if (state.lockedUntil() != null) {
            unknownAccountAttempts.remove(buildKey(normalizedUsername, clientKey));
        }
    }

    private void recordUnknownAccountFailure(String normalizedUsername, String clientKey, LocalDateTime now) {
        String key = buildKey(normalizedUsername, clientKey);
        Instant nowInstant = Instant.now();
        AttemptState previous = unknownAccountAttempts.get(key);
        unknownAccountAttempts.compute(key, (ignored, current) -> {
            AttemptState state = current;
            if (state == null || (state.lockedUntil() != null && !state.lockedUntil().isAfter(nowInstant))) {
                state = new AttemptState(0, null);
            }
            int nextFailures = state.failures() + 1;
            Instant lockedUntil = nextFailures >= Math.max(maxFailures, 1)
                    ? nowInstant.plusSeconds(Math.max(lockDurationSeconds, 1))
                    : null;
            return new AttemptState(nextFailures, lockedUntil);
        });

        // 锁定跃迁检测（与批次1内存版同口径）：此前未在锁而本次进入锁定 → 发 LOGIN_LOCKOUT 事件
        AttemptState updated = unknownAccountAttempts.get(key);
        boolean lockJustTriggered = updated != null && updated.lockedUntil() != null
                && updated.lockedUntil().isAfter(nowInstant)
                && (previous == null || previous.lockedUntil() == null
                        || !previous.lockedUntil().isAfter(nowInstant));
        if (lockJustTriggered) {
            eventPublisher.publishEvent(new LoginLockoutEvent(
                    normalizedUsername, updated.failures(), Math.max(lockDurationSeconds, 1)));
        }
    }

    private String normalizeUsername(String username) {
        return username == null ? "" : username.trim().toLowerCase();
    }

    private String buildKey(String normalizedUsername, String clientKey) {
        String normalizedClientKey = clientKey == null ? "unknown" : clientKey.trim().toLowerCase();
        return normalizedUsername + "@" + normalizedClientKey;
    }

    private record AttemptState(int failures, Instant lockedUntil) {
    }
}
