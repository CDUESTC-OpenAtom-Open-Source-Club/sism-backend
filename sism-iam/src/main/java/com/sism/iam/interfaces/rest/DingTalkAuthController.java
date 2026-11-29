package com.sism.iam.interfaces.rest;

import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.application.service.AuthService;
import com.sism.iam.integration.dingtalk.DingTalkProperties;
import com.sism.common.ApiResponse;
import com.sism.shared.application.dto.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 钉钉免登入口：H5 微应用内用免登码换取本系统登录态。
 */
@RestController
@RequestMapping("/api/v1/auth/dingtalk")
@RequiredArgsConstructor
@Tag(name = "钉钉免登", description = "钉钉 H5 微应用免登相关接口")
public class DingTalkAuthController {

    private final AuthService authService;
    private final DingTalkProperties dingTalkProperties;

    public record DingTalkLoginRequest(@NotBlank(message = "免登码不能为空") String authCode) {
    }

    /**
     * 扫码登录请求。字段名与免登一致（authCode），但语义是钉钉回调带回的
     * 一次性临时授权码（tmp_auth_code），不是 H5 JSAPI 免登码。
     */
    public record DingTalkQrLoginRequest(
            @NotBlank(message = "扫码授权码不能为空") String authCode
    ) {
    }

    /**
     * @param dingTalkUserId 可空。传了就与当前登录身份的钉钉号核对，不一致拒绝；不传以令牌里的账号为准
     * @param targetSysUserId 要切到的系统账号，必须与当前登录身份绑在同一个钉钉号上
     */
    public record DingTalkSwitchIdentityRequest(
            String dingTalkUserId,
            @NotNull(message = "目标账号不能为空") Long targetSysUserId
    ) {
    }

    @PostMapping("/login")
    @Operation(summary = "钉钉免登")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid @RequestBody DingTalkLoginRequest request) {
        LoginResponse response = authService.loginByDingTalk(request.authCode());
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/qr-login")
    @Operation(summary = "钉钉扫码登录",
            description = "电脑浏览器扫码回调带回的临时授权码换取本系统登录态；"
                    + "成功响应与免登同构（含 identities 多身份）")
    public ResponseEntity<ApiResponse<LoginResponse>> qrLogin(
            @Valid @RequestBody DingTalkQrLoginRequest request) {
        LoginResponse response = authService.loginByDingTalkQr(request.authCode());
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @PostMapping("/switch")
    @Operation(summary = "切换钉钉身份",
            description = "同一钉钉号绑定的多个系统账号之间切换，返回目标账号的新令牌。"
                    + "需携带当前身份的令牌，旧令牌不失效")
    public ResponseEntity<ApiResponse<LoginResponse>> switchIdentity(
            @AuthenticationPrincipal CurrentUser currentUser,
            @Valid @RequestBody DingTalkSwitchIdentityRequest request) {
        if (currentUser == null || currentUser.getId() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error(2000, "未登录"));
        }
        LoginResponse response = authService.switchIdentity(
                request.dingTalkUserId(),
                request.targetSysUserId(),
                currentUser.getId()
        );
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @GetMapping("/status")
    @Operation(summary = "钉钉集成开关状态")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status() {
        return ResponseEntity.ok(ApiResponse.success(Map.of(
                "enabled", dingTalkProperties.isEnabled(),
                "configured", dingTalkProperties.isConfigured(),
                "corpId", dingTalkProperties.getCorpId() == null ? "" : dingTalkProperties.getCorpId(),
                // 扫码登录（原型）：corpId 齐备即视为可用；回调地址原样下发（可能为空，前端用当前页面地址兜底）
                "qrLoginEnabled", dingTalkProperties.isQrLoginConfigured(),
                "qrRedirectUri", dingTalkProperties.resolveQrRedirectUri(),
                // 应用 appKey（OAuth2 client_id，公开信息）：前端构建扫码授权参数直接用，
                // 不再从 env 注入，避免前后端各配一份
                "clientId", dingTalkProperties.getAppKey() == null ? "" : dingTalkProperties.getAppKey()
        )));
    }
}
