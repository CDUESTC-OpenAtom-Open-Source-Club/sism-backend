package com.sism.iam.domain.user;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sism.iam.domain.access.Role;
import com.sism.shared.domain.model.base.AggregateRoot;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

@Getter
@Setter
@Entity
@Table(name = "sys_user")
@Access(AccessType.FIELD)
public class User extends AggregateRoot<Long> {

    @Id
    @SequenceGenerator(name="User_IdSeq", sequenceName="sys_user_user_id_seq", allocationSize=1)
    @GeneratedValue(strategy=GenerationType.SEQUENCE, generator="User_IdSeq")
    @Column(name = "id")
    private Long id;

    @Column(name = "username", nullable = false, unique = true)
    private String username;

    @JsonIgnore
    @Column(name = "password_hash", nullable = false)
    private String password;

    @Column(name = "real_name", nullable = false)
    private String realName;

    @Column(name = "email", length = 100, unique = true)
    private String email;

    @Column(name = "phone", length = 20, unique = true)
    private String phone;

    @Column(name = "sso_id")
    private String ssoId;

    @Column(name = "org_id", nullable = false)
    private Long orgId;

    @Column(name = "is_active", nullable = false)
    private Boolean isActive = true;

    @Column(name = "avatar_url", length = 500)
    private String avatarUrl;

    @Column(name = "token_version", nullable = false)
    private Long tokenVersion = 0L;

    @Column(name = "is_demo", nullable = false)
    private Boolean isDemo = false;

    /**
     * 等保批次3a：密码最后一次设置/修改时间。超过 password.max-age-days（默认 90 天）
     * 登录时强制改密；存量行为 V110 迁移执行日，新用户注册/改密/重置时刷新。
     * 列带 DEFAULT CURRENT_TIMESTAMP（V110）：种子等裸 SQL INSERT 不经 JPA 也能取到
     * 当前时间，NULL 会被登录判定视同过期误触发强制改密。
     */
    @Column(name = "password_changed_at")
    private LocalDateTime passwordChangedAt;

    /** 等保批次3a：下次登录必须改密（邮箱验证码重置密码后置 true，改密成功后清除）。 */
    @Column(name = "must_change_password")
    private Boolean mustChangePassword = false;

    /** 等保批次3a：连续登录失败次数（DB 落库，达阈值触发锁定；成功登录清零）。 */
    @Column(name = "failed_login_attempts")
    private Integer failedLoginAttempts;

    /** 等保批次3a：登录锁定截止时间；到期自动恢复。 */
    @Column(name = "locked_until")
    private LocalDateTime lockedUntil;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
        name = "sys_user_role",
        joinColumns = @JoinColumn(name = "user_id"),
        inverseJoinColumns = @JoinColumn(name = "role_id")
    )
    private Set<Role> roles = new HashSet<>();

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    @Override
    public void validate() {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Password is required");
        }
        if (realName == null || realName.isBlank()) {
            throw new IllegalArgumentException("Real name is required");
        }
    }
}
