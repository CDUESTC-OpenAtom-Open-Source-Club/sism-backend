-- V109（2026-12-07 等保批次1：安全审计）：
-- audit_log.action 原 CHECK（V1 baseline 第 689 行）只放行业务动作
-- CREATE/UPDATE/DELETE/APPROVE/ARCHIVE/RESTORE，认证链路安全事件
-- （登录成功/登录失败/登出/登录锁定）无法落审计表。
-- 本迁移替换 action CHECK：旧六枚举 + LOGIN_SUCCESS/LOGIN_FAILURE/LOGOUT/LOGIN_LOCKOUT。
-- 同时替换 entity_type CHECK：原九枚举 + 'ROLE'——角色管理审计的目标对象是角色，
-- 复用 'USER' 语义错误，必须放新枚举才能落库（V1 第 690 行的 entity_type CHECK 不含 ROLE）。
-- 已应用的历史迁移不可修改（铁律），故新增本文件，不改 V1。
-- 约束名沿用 audit_log_action_check / audit_log_entity_type_check，写法保持 V1 的 varchar 数组风格。
--
-- 配套约定（安全事件写入方见 com.sism.shared.audit.SecurityAuditRecorder）：
-- - 认证事件（登录成功/失败/登出/锁定）entity_type='USER'；
-- - 登录成功/失败对应到具体用户时 entity_id=用户 id、actor_user_id=该用户 id；
-- - 账号不存在的失败尝试与登录锁定 entity_id 固定写 0、actor_user_id 置空
--   （actor_user_id 有 FK 指向 sys_user，0 不指向任何用户；尝试的账号记在 reason 里）；
-- - 角色管理审计 entity_type='ROLE'，entity_id=角色 id。

ALTER TABLE public.audit_log DROP CONSTRAINT audit_log_action_check;
ALTER TABLE public.audit_log DROP CONSTRAINT audit_log_entity_type_check;

ALTER TABLE public.audit_log ADD CONSTRAINT audit_log_action_check
    CHECK (((action)::text = ANY (ARRAY[
        ('CREATE'::character varying)::text,
        ('UPDATE'::character varying)::text,
        ('DELETE'::character varying)::text,
        ('APPROVE'::character varying)::text,
        ('ARCHIVE'::character varying)::text,
        ('RESTORE'::character varying)::text,
        ('LOGIN_SUCCESS'::character varying)::text,
        ('LOGIN_FAILURE'::character varying)::text,
        ('LOGOUT'::character varying)::text,
        ('LOGIN_LOCKOUT'::character varying)::text])));

ALTER TABLE public.audit_log ADD CONSTRAINT audit_log_entity_type_check
    CHECK (((entity_type)::text = ANY (ARRAY[
        ('ORG'::character varying)::text,
        ('USER'::character varying)::text,
        ('CYCLE'::character varying)::text,
        ('TASK'::character varying)::text,
        ('INDICATOR'::character varying)::text,
        ('MILESTONE'::character varying)::text,
        ('REPORT'::character varying)::text,
        ('ADHOC_TASK'::character varying)::text,
        ('ALERT'::character varying)::text,
        ('ROLE'::character varying)::text])));
