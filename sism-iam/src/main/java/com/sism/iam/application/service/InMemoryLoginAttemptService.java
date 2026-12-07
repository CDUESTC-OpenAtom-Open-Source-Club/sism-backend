package com.sism.iam.application.service;

import com.sism.iam.application.LoginLockoutEvent;
import com.sism.shared.domain.exception.AuthenticationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class InMemoryLoginAttemptService implements LoginAttemptService {

    private final Map<String, AttemptState> attempts = new ConcurrentHashMap<>();

    /**
     * 2026-12-07 等保批次1：锁定触发走 Spring 事件（LoginLockoutEvent），
     * 由 LoginAuditListener 落 audit_log。本类此前无任何 Spring 上下文依赖，
     * 事件方案是侵入最小的落审计通道：只依赖 ApplicationEventPublisher 接口，
     * 不把审计/JdbcTemplate 依赖引入登录尝试服务，锁定语义零改动。
     */
    private final ApplicationEventPublisher eventPublisher;

    @Value("${auth.login.max-failures:5}")
    private int maxFailures;

    @Value("${auth.login.lock-duration-seconds:900}")
    private long lockDurationSeconds;

    public InMemoryLoginAttemptService(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    @Override
    public void assertNotBlocked(String username, String clientKey) {
        AttemptState state = attempts.get(buildKey(username, clientKey));
        if (state == null) {
            return;
        }

        Instant now = Instant.now();
        if (state.lockedUntil() != null && state.lockedUntil().isAfter(now)) {
            long remainingSeconds = Duration.between(now, state.lockedUntil()).toSeconds();
            throw new AuthenticationException(
                    "USER_LOCKED",
                    "登录失败次数过多，请在 " + Math.max(remainingSeconds, 1) + " 秒后重试"
            );
        }

        if (state.lockedUntil() != null && !state.lockedUntil().isAfter(now)) {
            attempts.remove(buildKey(username, clientKey));
        }
    }

    @Override
    public void recordFailure(String username, String clientKey) {
        String key = buildKey(username, clientKey);
        Instant now = Instant.now();
        AttemptState previous = attempts.get(key);
        attempts.compute(key, (ignored, current) -> {
            AttemptState state = current;
            if (state == null || (state.lockedUntil() != null && !state.lockedUntil().isAfter(now))) {
                state = new AttemptState(0, null);
            }

            int nextFailures = state.failures() + 1;
            Instant lockedUntil = nextFailures >= Math.max(maxFailures, 1)
                    ? now.plusSeconds(Math.max(lockDurationSeconds, 1))
                    : null;
            return new AttemptState(nextFailures, lockedUntil);
        });

        // 锁定跃迁检测：此前未在锁（无记录/无锁/锁已过期）而本次进入锁定 → 锁定触发那一刻，发事件落审计。
        // 已在锁内则不重复发（锁定期间的尝试在 assertNotBlocked 处拦截，走不到这里）。
        AttemptState updated = attempts.get(key);
        boolean lockJustTriggered = updated != null && updated.lockedUntil() != null && updated.lockedUntil().isAfter(now)
                && (previous == null || previous.lockedUntil() == null || !previous.lockedUntil().isAfter(now));
        if (lockJustTriggered) {
            eventPublisher.publishEvent(new LoginLockoutEvent(
                    username, updated.failures(), Math.max(lockDurationSeconds, 1)));
        }
    }

    @Override
    public void recordSuccess(String username, String clientKey) {
        attempts.remove(buildKey(username, clientKey));
    }

    private String buildKey(String username, String clientKey) {
        String normalizedUsername = username == null ? "" : username.trim().toLowerCase();
        String normalizedClientKey = clientKey == null ? "unknown" : clientKey.trim().toLowerCase();
        return normalizedUsername + "@" + normalizedClientKey;
    }

    private record AttemptState(int failures, Instant lockedUntil) {
    }
}
