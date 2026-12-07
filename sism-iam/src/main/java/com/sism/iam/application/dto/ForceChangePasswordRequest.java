package com.sism.iam.application.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 强制改密请求（等保批次3a）：密码过期或被标记 must_change_password 的用户，
 * 凭登录时下发的改密专用短令牌（scope=password-change）在此端点完成改密。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ForceChangePasswordRequest {

    /** 登录响应里下发的改密专用令牌（changePasswordToken 字段）。 */
    @NotBlank(message = "改密令牌不能为空")
    private String changePasswordToken;

    @NotBlank(message = "请输入新密码")
    private String newPassword;
}
