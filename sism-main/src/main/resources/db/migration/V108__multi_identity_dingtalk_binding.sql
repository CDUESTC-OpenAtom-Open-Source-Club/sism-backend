-- 2026-11-28 多身份切换：一个钉钉账号可绑定多个系统账号（同一自然人的多个部门席位）
--
-- 背景：V86 建表时 dingtalk_user_id 单列唯一，一个钉钉号只能绑一个账号。而 sys_user.org_id
-- 单值、审批候选人按 user.org_id 过滤，「同一人在战略部是填报人、在教务处是审核人」
-- 只能是两条 sys_user，各自一条钉钉绑定。
--
-- 本迁移只做唯一键换代（约束替换写法与 V34/V70/V82/V100 一致）：
--   ① 去掉 dingtalk_user_id 单列唯一约束；
--   ② 唯一键换成 (dingtalk_user_id, sys_user_id)，同一对绑定仍不可重复；
--   ③ 补 dingtalk_user_id 索引，免登与身份切换按钉钉号取全部绑定。
-- sys_user_id 单列唯一 uk_sys_dingtalk_binding_user 保留不动：一个系统账号仍只属于一个钉钉号。
-- 不动 sys_user / sys_user_role / 业务表，不做数据迁移。
--
-- 历史库安全性：存量数据在旧约束下 dingtalk_user_id 本就唯一，新复合唯一键是它的超集，
-- 建约束必然成功。
--
-- OpenTenbase 部署链（migration-opentenbase-followups）当前止步 V103，
-- V104-V107 与本迁移同策略仅入主链，需对齐时另行同步。

-- 一个钉钉账号可绑定多个系统账号（同一自然人的多个部门席位）
ALTER TABLE sys_dingtalk_binding
    DROP CONSTRAINT IF EXISTS uk_sys_dingtalk_binding_dingtalk_user;

ALTER TABLE sys_dingtalk_binding
    ADD CONSTRAINT uk_sys_dingtalk_binding_dingtalk_user_sys_user
    UNIQUE (dingtalk_user_id, sys_user_id);

CREATE INDEX IF NOT EXISTS idx_sys_dingtalk_binding_dingtalk_user
    ON sys_dingtalk_binding(dingtalk_user_id);
