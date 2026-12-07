package com.sism.iam.application.dto;

import com.sism.iam.domain.user.User;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * LoginResponse - 登录响应DTO
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class LoginResponse {
    private String token;
    private String accessToken;
    private String refreshToken;
    private Long expiresIn;
    private String type = "Bearer";
    private String tokenType = "Bearer";
    private Long userId;
    private String username;
    private String realName;
    private UserInfo user;
    /**
     * 等保批次3a：密码已过期或被标记 must_change_password 时为 true——此时不发业务令牌
     * （token/accessToken/refreshToken 为空），改发 changePasswordToken（改密专用短令牌），
     * 前端引导用户走 POST /api/v1/auth/force-change-password。正常登录恒为 false，
     * 响应体与批次3a 之前完全一致（向后兼容，老前端无感知）。
     */
    private boolean forcePasswordChange = false;
    /** 改密专用短令牌（scope=password-change，默认 2h），仅 forcePasswordChange=true 时返回。 */
    private String changePasswordToken;
    /**
     * 当前钉钉号可切换的全部身份，按席位排序（slot=1 是一号，也是免登默认登录的账号）。
     * 钉钉免登、身份切换、以及绑定了钉钉号的账号密码登录都会填充；
     * 未绑定钉钉的账号密码登录为空列表。
     */
    private List<IdentityDTO> identities = List.of();

    public static LoginResponse fromUser(User user, String accessToken, String refreshToken, long expiresIn) {
        return fromUser(
                user,
                user.getRoles().stream().map(role -> role.getRoleCode()).toList(),
                null,
                null,
                List.of(),
                accessToken,
                refreshToken,
                expiresIn
        );
    }

    public static LoginResponse fromUser(
            User user,
            List<String> roleCodes,
            String orgName,
            String orgType,
            List<String> permissions,
            String accessToken,
            String refreshToken,
            long expiresIn
    ) {
        LoginResponse response = new LoginResponse();
        response.setToken(accessToken);
        response.setAccessToken(accessToken);
        response.setRefreshToken(refreshToken);
        response.setExpiresIn(expiresIn);
        response.setType("Bearer");
        response.setTokenType("Bearer");
        response.setUserId(user.getId());
        response.setUsername(user.getUsername());
        response.setRealName(user.getRealName());
        response.setUser(new UserInfo(
                user.getId(),
                user.getUsername(),
                user.getRealName(),
                user.getEmail(),
                user.getPhone(),
                user.getOrgId(),
                orgName,
                orgType,
                roleCodes,
                permissions
        ));
        return response;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserInfo {
        private Long id;
        private String username;
        private String realName;
        private String email;
        private String phone;
        private Long orgId;
        private String orgName;
        private String orgType;
        private List<String> roles;
        /** 有效权限码：后端按「角色 + 组织作用域」计算后下发，前端只消费、不再硬编码 */
        private List<String> permissions;
    }

    /**
     * 一个可切换的身份 = 一条系统账号（一个部门席位）。
     *
     * @param slot 席位号，从 1 开始，按 sys_user_id 升序编号；登录后保持不变，切换身份不重排
     * @param realName 该席位账号的姓名（sys_user.real_name），前端身份菜单按它显示各身份自己的姓名
     */
    public record IdentityDTO(
            Long sysUserId,
            Long orgId,
            String orgName,
            String orgType,
            List<String> roles,
            Integer slot,
            String realName
    ) {
    }
}
