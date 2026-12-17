package com.sism.iam.integration.casdoor.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 学校统一身份（Casdoor sub）与系统账号的手动一对一绑定。
 *
 * <p>映射策略（2026-12-15 拍板）：不做首次登录自动建号——管理员按学校提供的
 * 用户名单预先建好账号并绑定工号，未绑定的 Casdoor 身份登录一律拒绝（CASDOOR_UNBOUND）。
 * 一个 Casdoor sub 绑一个系统账号，一个系统账号也只认一个 sub（双向唯一）。
 */
@Entity
@Table(name = "sys_casdoor_binding", uniqueConstraints = {
        @UniqueConstraint(name = "uk_sys_casdoor_binding_sub", columnNames = {"casdoor_sub"}),
        @UniqueConstraint(name = "uk_sys_casdoor_binding_user", columnNames = {"sys_user_id"})
})
@Getter
@Setter
public class CasdoorUserBinding {

    /** 绑定来源：本期全部为管理员手动映射（MANUAL）。 */
    public static final String SOURCE_MANUAL = "MANUAL";

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "sys_casdoor_binding_id_gen")
    @SequenceGenerator(name = "sys_casdoor_binding_id_gen", sequenceName = "sys_casdoor_binding_id_seq", allocationSize = 1)
    private Long id;

    @Column(name = "sys_user_id", nullable = false, unique = true)
    private Long sysUserId;

    /** Casdoor userinfo 的 sub：跨系统唯一、不随工号/学号变更，作为映射主键。 */
    @Column(name = "casdoor_sub", nullable = false, unique = true, length = 64)
    private String casdoorSub;

    /** userinfo.username / preferred_username（多为工号或学号），留档便于人工核对。 */
    @Column(name = "casdoor_username", length = 100)
    private String casdoorUsername;

    /** userinfo.name（姓名），留档便于管理员核对绑定关系。 */
    @Column(name = "casdoor_name", length = 100)
    private String casdoorName;

    /** userinfo.dw（校内单位），留档；组织映射以人工绑定时的 sys_user 为准。 */
    @Column(name = "casdoor_dw", length = 100)
    private String casdoorDw;

    @Column(name = "bound_source", nullable = false, length = 16)
    private String boundSource = SOURCE_MANUAL;

    @Column(name = "bound_at", nullable = false)
    private LocalDateTime boundAt = LocalDateTime.now();

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
