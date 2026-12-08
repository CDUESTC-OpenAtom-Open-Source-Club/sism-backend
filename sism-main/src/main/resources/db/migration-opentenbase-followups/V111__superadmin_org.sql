-- V111（2026-12-08 权限收窄配套）：新增「超级管理员」组织。
--
-- 背景：权限校验原先只看 org.type = 'admin'，系统里任何 admin 类型组织都会
-- 自动获得管理员入口。本迁移补一条独立的超级管理员组织记录，同时三处
-- hasAdminOrgAccess 收窄为「type = admin 且 orgId = 35」——新增组织只作为
-- 组织树数据存在，不自动继承管理员入口。
--
-- id 1000 避开现有组织 id（35-66），不复用战略发展部的 35；top 层无父组织。

INSERT INTO public.sys_org (
    id, name, type, is_active, sort_order, parent_org_id, level, is_deleted, created_at, updated_at
)
VALUES (
    1000, '超级管理员', 'admin', true, 9999, NULL, 1, false, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
)
ON CONFLICT (id) DO NOTHING;
