package com.sism.iam.application.service;

import com.sism.iam.application.LoginLockoutEvent;
import com.sism.shared.audit.SecurityAuditRecorder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 登录安全事件 → audit_log（2026-12-07 等保批次1：安全审计）。
 *
 * <p>登录锁定服务（等保批次3a 落库版 DatabaseLoginAttemptService，原 InMemoryLoginAttemptService）
 * 发布 {@link LoginLockoutEvent}（锁定触发那一刻），
 * 这里同步监听并落 LOGIN_LOCKOUT 审计。写入失败由 SecurityAuditRecorder 内部吞掉
 * （可用性优先，不阻断登录链路），本监听器不做额外处理。
 */
@Component
@RequiredArgsConstructor
public class LoginAuditListener {

    private final SecurityAuditRecorder securityAuditRecorder;

    @EventListener
    public void onLoginLockout(LoginLockoutEvent event) {
        securityAuditRecorder.recordLoginLockout(
                event.username(), event.failures(), event.lockDurationSeconds());
    }
}
