package com.sism.shared.audit;

import com.sism.shared.application.dto.CurrentUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * 等保安全审计写入器（批次1，2026-12-07）。
 *
 * <p>落库目标：audit_log（表结构见 V1 baseline :674-693，action 枚举由 V109 放宽）。
 * 覆盖等保「安全审计」要求的认证链路事件（登录成功/失败/登出/登录锁定），
 * 以及用户/组织/角色管理操作。sism 里此前没有任何 audit_log 的写入通道
 * （AuditLogRepository 只有读方法声明、无实现类），本类用原生 SQL INSERT 补上。
 *
 * <p>事务策略：统一 PROPAGATION_REQUIRES_NEW。原因：
 * 登录链路外层是 readOnly 事务（只读事务里 INSERT 会被 PostgreSQL 拒绝），
 * 审计必须挂起外层另开事务；管理操作链路虽然可以并入外层事务，
 * 但统一独立提交可保证「业务回滚审计不丢」（审计宁可多记、不可少记）。
 *
 * <p>可用性优先：audit 写入失败只记 error 日志，不抛出、不阻断业务——
 * 审计是旁路，不能拖垮登录与管理主链路。
 */
@Component
@Slf4j
public class SecurityAuditRecorder {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTemplate;

    public SecurityAuditRecorder(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewTemplate = template;
    }

    /** 登录成功 */
    public void recordLoginSuccess(Long userId, String account) {
        record("LOGIN_SUCCESS", "USER", userId, userId, null, "account=" + account);
    }

    /**
     * 登录失败。userId 可空：账号不存在（无法对应到具体用户）时 entity_id 按约定写 0、
     * actor_user_id 置空（FK 指向 sys_user，0 不指向任何用户），尝试的账号记入 reason。
     */
    public void recordLoginFailure(Long userId, String attemptedAccount, String failReason) {
        record("LOGIN_FAILURE", "USER", userId == null ? 0L : userId, userId, null,
                "account=" + attemptedAccount + (failReason == null || failReason.isBlank() ? "" : ", reason=" + failReason));
    }

    /** 登出；token 解析不出用户（无效/过期令牌）时不记。 */
    public void recordLogout(Long userId) {
        if (userId == null) {
            return;
        }
        record("LOGOUT", "USER", userId, userId, null, null);
    }

    /** 登录锁定触发（失败次数达到阈值、锁定生效那一刻）。 */
    public void recordLoginLockout(String account, int failures, long lockDurationSeconds) {
        record("LOGIN_LOCKOUT", "USER", 0L, null, null,
                "account=" + account + ", failures=" + failures + ", lockSeconds=" + lockDurationSeconds);
    }

    /**
     * 密码变更类事件（等保批次3a：改密成功/重置密码/强制改密）。
     * action=UPDATE、entity_type=USER 沿用 V109 放宽后的枚举（不新增枚举值），
     * changeType 记入 reason 标明类别：change（自助改密）/ reset（邮箱验证码重置）/
     * force-change（密码过期或被标记后的强制改密）。actor 记用户本人。
     */
    public void recordPasswordChange(Long userId, String changeType) {
        record("UPDATE", "USER", userId, userId, null, "password-change type=" + changeType);
    }

    /**
     * 用户/组织/角色管理操作（create/update/delete 成功路径）。
     * actor=当前登录管理员（从 SecurityContext 解析，与 JpaAuditConfig.auditorProvider 同口径）。
     * detail 记目标对象标识（用户名/角色码/组织名等），记入 reason 列。
     */
    public void recordManagementAction(String action, String entityType, Long entityId, String detail) {
        CurrentUser actor = currentActor();
        record(action, entityType, entityId,
                actor == null ? null : actor.getId(),
                actor == null ? null : actor.getOrgId(),
                detail);
    }

    private void record(String action, String entityType, Long entityId,
                        Long actorUserId, Long actorOrgId, String reason) {
        try {
            requiresNewTemplate.executeWithoutResult(status -> jdbcTemplate.update(
                    "INSERT INTO audit_log (entity_type, entity_id, action, reason, actor_user_id, actor_org_id, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    entityType, entityId, action, reason, actorUserId, actorOrgId, LocalDateTime.now()));
        } catch (Exception e) {
            // 可用性优先：审计是旁路，失败仅记错误日志，不阻断业务
            log.error("audit_log 写入失败（旁路不阻断业务）action={} entityType={} entityId={}",
                    action, entityType, entityId, e);
        }
    }

    /** 与 JpaAuditConfig.auditorProvider 同口径解析当前登录人；无认证上下文（登录请求本身）返回 null。 */
    private CurrentUser currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getPrincipal())) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof CurrentUser currentUser) {
            return currentUser;
        }
        // 兜底：principal 直接是用户 id（Long/数字字符串/UserDetails 数字用户名）
        Long actorId = null;
        if (principal instanceof Long id) {
            actorId = id;
        } else if (principal instanceof String s && s.matches("\\d+")) {
            actorId = Long.parseLong(s);
        } else if (principal instanceof UserDetails userDetails
                && userDetails.getUsername() != null && userDetails.getUsername().matches("\\d+")) {
            actorId = Long.parseLong(userDetails.getUsername());
        }
        return actorId == null ? null : new CurrentUser(actorId, null, null, null, null, null);
    }
}
