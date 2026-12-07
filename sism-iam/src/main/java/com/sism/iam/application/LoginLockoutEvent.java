package com.sism.iam.application;

/**
 * 登录锁定触发事件（2026-12-07 等保批次1：安全审计）。
 *
 * <p>登录锁定服务（等保批次3a 落库版 DatabaseLoginAttemptService）判定失败次数达到阈值、
 * 锁定生效那一刻发布；
 * 由 LoginAuditListener 监听并落 audit_log（LOGIN_LOCKOUT）。
 * 发布方只依赖 Spring 事件接口、不感知审计实现，保持登录尝试服务与落库通道解耦。
 *
 * @param username            触发锁定的账号（原样，未规范化）
 * @param failures            累计失败次数
 * @param lockDurationSeconds 锁定时长（秒）
 */
public record LoginLockoutEvent(String username, int failures, long lockDurationSeconds) {
}
