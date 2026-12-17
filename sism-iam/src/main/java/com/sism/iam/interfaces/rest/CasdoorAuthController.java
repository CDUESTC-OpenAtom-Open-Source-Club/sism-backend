package com.sism.iam.interfaces.rest;

import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.application.service.AuthService;
import com.sism.iam.integration.casdoor.CasdoorProperties;
import com.sism.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 学校统一身份认证（Casdoor，cas.cduestc.cn）登录入口。
 *
 * <p>流程：前端跳学校 Casdoor 授权页（state 自生成自校验，防 CSRF）→
 * 授权后带 code 回调前端 → 前端把 code 交给本控制器 → 后端换码取身份 →
 * 按手动绑定关系签发 SISM 登录态（结构与其他登录端点完全同构，前端零特判）。
 *
 * <p>clientSecret 仅后端持有，前端只能拿到 clientId（公开信息）与回调地址。
 */
@RestController
@RequestMapping("/api/v1/auth/casdoor")
@RequiredArgsConstructor
@Tag(name = "统一身份认证", description = "学校 Casdoor OAuth2 登录相关接口")
public class CasdoorAuthController {

    private final AuthService authService;
    private final CasdoorProperties casdoorProperties;

    public record CasdoorLoginRequest(@NotBlank(message = "统一身份授权码不能为空") String code) {
    }

    @PostMapping("/login")
    @Operation(summary = "统一身份认证登录",
            description = "学校 Casdoor 授权码换取本系统登录态；"
                    + "响应与账密/钉钉登录同构（含 identities 多身份，Casdoor 登录暂为单身份）")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid @RequestBody CasdoorLoginRequest request) {
        LoginResponse response = authService.loginByCasdoor(request.code());
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @GetMapping("/status")
    @Operation(summary = "统一身份认证开关状态",
            description = "前端据此决定是否显示登录入口；clientId 与回调地址为公开信息，"
                    + "授权 URL 由前端拼装（state 在前端生成并校验）")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status() {
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "enabled", casdoorProperties.isEnabled(),
                "configured", casdoorProperties.isConfigured(),
                "clientId", casdoorProperties.getClientId() == null ? "" : casdoorProperties.getClientId(),
                "redirectUri", casdoorProperties.getRedirectUri() == null ? "" : casdoorProperties.getRedirectUri(),
                "host", casdoorProperties.getHost() == null ? "" : casdoorProperties.getHost()
        )));
    }
}
