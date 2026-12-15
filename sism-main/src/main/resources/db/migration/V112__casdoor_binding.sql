-- 2026-12-15 学校统一身份认证（Casdoor）手动一对一绑定表
--
-- 映射策略（用户拍板）：不做首次登录自动建号。管理员按学校提供的用户名单
-- 预先建好系统账号并绑定 Casdoor sub，未绑定的统一身份登录一律拒绝。
--
-- casdoor_sub 是 userinfo.sub（跨系统唯一、不随工号/学号变更），作为映射主键；
-- casdoor_username/name/dw 仅为管理员核对绑定关系的留档快照，登录时不参与判定。
-- 双向唯一：一个 sub 只绑一个系统账号，一个系统账号只认一个 sub
-- （Casdoor 侧无钉钉那种「一号多席位」诉求，多席位走系统内多身份体系）。
--
-- 只建新表，不动 sys_user / sys_dingtalk_binding / 业务表。

CREATE TABLE IF NOT EXISTS sys_casdoor_binding (
    id BIGSERIAL PRIMARY KEY,
    sys_user_id BIGINT NOT NULL,
    casdoor_sub VARCHAR(64) NOT NULL,
    casdoor_username VARCHAR(100),
    casdoor_name VARCHAR(100),
    casdoor_dw VARCHAR(100),
    bound_source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    bound_at TIMESTAMP NOT NULL DEFAULT NOW(),
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_sys_casdoor_binding_user FOREIGN KEY (sys_user_id) REFERENCES sys_user(id),
    CONSTRAINT uk_sys_casdoor_binding_sub UNIQUE (casdoor_sub),
    CONSTRAINT uk_sys_casdoor_binding_user UNIQUE (sys_user_id)
);

CREATE INDEX IF NOT EXISTS idx_sys_casdoor_binding_dw
    ON sys_casdoor_binding(casdoor_dw);
