-- V110（2026-12-07 等保批次3a：身份鉴别与会话加固）：
-- sys_user 新增密码有效期与登录锁定两组列，配套代码见 sism-iam（PasswordPolicy /
-- LoginAttemptService 实现 / AuthService 强制改密流）。
--
-- 1) 密码有效期：password_changed_at 记录密码最后一次设置/修改时间，超过
--    password.max-age-days（默认 90 天）登录时强制改密（不发业务 token，发改密专用
--    短令牌）；must_change_password 标记「下次登录必须改密」（邮箱验证码重置密码后置 true）。
-- 2) 登录失败锁定：failed_login_attempts / locked_until 落库，替代原内存
--    ConcurrentHashMap（重启清零、多实例不共享）。阈值与时长沿用 auth.login.* 配置。
--
-- 关键口径：存量行 password_changed_at 置为迁移执行日（CURRENT_TIMESTAMP），
-- 绝不取 created_at——否则历史账号按创建日起算会在上线瞬间全员过期、被迫改密。
-- 已应用的历史迁移不可修改（铁律），故新增本文件，不改 V1。
-- 列定义全部 IF NOT EXISTS + 先补后置约束的写法，保证可重复执行（V2 模板约定）。

-- password_changed_at 带 DEFAULT CURRENT_TIMESTAMP：除存量回填外，还覆盖
-- 种子加载等裸 SQL INSERT（不经 JPA、不会走应用层显式赋值的行），否则这些行
-- 该列为 NULL，登录会被视同过期误触发强制改密（2026-12-07 本地回归实测踩坑）。
ALTER TABLE public.sys_user ADD COLUMN IF NOT EXISTS password_changed_at timestamp DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE public.sys_user ADD COLUMN IF NOT EXISTS must_change_password boolean DEFAULT false;
ALTER TABLE public.sys_user ADD COLUMN IF NOT EXISTS failed_login_attempts integer DEFAULT 0;
ALTER TABLE public.sys_user ADD COLUMN IF NOT EXISTS locked_until timestamp;

-- 存量行补默认值（PG 11+ ADD COLUMN DEFAULT 对存量行生效，此处显式 UPDATE 兜底
-- 重复执行与异常中断的半途状态）；password_changed_at 绝不回填 created_at。
UPDATE public.sys_user SET password_changed_at = CURRENT_TIMESTAMP
WHERE password_changed_at IS NULL;
UPDATE public.sys_user SET must_change_password = false
WHERE must_change_password IS NULL;
UPDATE public.sys_user SET failed_login_attempts = 0
WHERE failed_login_attempts IS NULL;

COMMENT ON COLUMN public.sys_user.password_changed_at IS
    '密码最后一次设置/修改时间（等保批次3a：超 password.max-age-days 天登录强制改密；存量行为迁移执行日）';
COMMENT ON COLUMN public.sys_user.must_change_password IS
    '下次登录必须修改密码（等保批次3a：邮箱验证码重置密码后置 true，改密成功后清除）';
COMMENT ON COLUMN public.sys_user.failed_login_attempts IS
    '连续登录失败次数（等保批次3a：达 auth.login.max-failures 触发锁定，成功登录清零）';
COMMENT ON COLUMN public.sys_user.locked_until IS
    '登录锁定截止时间（等保批次3a：DB 为准，多实例共享；到期自动恢复）';
