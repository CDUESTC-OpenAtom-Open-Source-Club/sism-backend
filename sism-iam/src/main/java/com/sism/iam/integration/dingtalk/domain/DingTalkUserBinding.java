package com.sism.iam.integration.dingtalk.domain;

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
 * 钉钉账号与系统账号的绑定。V108 起一个钉钉账号可绑定多个系统账号（同一自然人的多个部门席位），
 * 唯一键是 (dingtalk_user_id, sys_user_id)；一个系统账号仍只属于一个钉钉号。
 */
@Entity
@Table(name = "sys_dingtalk_binding", uniqueConstraints = {
        @UniqueConstraint(name = "uk_sys_dingtalk_binding_dingtalk_user_sys_user",
                columnNames = {"dingtalk_user_id", "sys_user_id"})
})
@Getter
@Setter
public class DingTalkUserBinding {

    public static final String SOURCE_AUTO = "AUTO";
    public static final String SOURCE_ADMIN = "ADMIN";

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "sys_dingtalk_binding_id_gen")
    @SequenceGenerator(name = "sys_dingtalk_binding_id_gen", sequenceName = "sys_dingtalk_binding_id_seq", allocationSize = 1)
    private Long id;

    @Column(name = "sys_user_id", nullable = false, unique = true)
    private Long sysUserId;

    @Column(name = "dingtalk_user_id", nullable = false)
    private String dingTalkUserId;

    @Column(name = "dingtalk_union_id")
    private String dingTalkUnionId;

    @Column(name = "dingtalk_name", length = 100)
    private String dingTalkName;

    @Column(name = "corp_id", length = 64)
    private String corpId;

    @Column(name = "mobile", length = 20)
    private String mobile;

    @Column(name = "bound_source", nullable = false, length = 16)
    private String boundSource = SOURCE_AUTO;

    @Column(name = "bound_at", nullable = false)
    private LocalDateTime boundAt = LocalDateTime.now();

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();
}
