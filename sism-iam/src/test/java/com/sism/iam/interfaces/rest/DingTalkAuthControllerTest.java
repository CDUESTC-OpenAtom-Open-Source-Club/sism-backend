package com.sism.iam.interfaces.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sism.common.ApiResponse;
import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.application.service.AuthService;
import com.sism.iam.integration.dingtalk.DingTalkProperties;
import com.sism.shared.application.dto.CurrentUser;
import com.sism.shared.domain.exception.AuthenticationException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.skyscreamer.jsonassert.JSONAssert;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * POST /api/v1/auth/dingtalk/switch 入口：必须带当前身份的令牌，服务层按令牌里的账号做归属校验。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DingTalkAuthController 身份切换入口")
class DingTalkAuthControllerTest {

    @Mock
    private AuthService authService;

    @Mock
    private DingTalkProperties dingTalkProperties;

    @Mock
    private CurrentUser currentUser;

    private DingTalkAuthController controller;

    @BeforeEach
    void setUp() {
        controller = new DingTalkAuthController(authService, dingTalkProperties);
    }

    @Test
    @DisplayName("未登录：401，不进入服务")
    void switchIdentityShouldRejectUnauthenticated() {
        ResponseEntity<ApiResponse<LoginResponse>> response = controller.switchIdentity(
                null,
                new DingTalkAuthController.DingTalkSwitchIdentityRequest("dt_zhangming", 100L)
        );

        assertEquals(401, response.getStatusCodeValue());
        assertEquals(2000, response.getBody().getCode());
        assertEquals("未登录", response.getBody().getMessage());
        verify(authService, never()).switchIdentity(any(), any(), any());
    }

    @Test
    @DisplayName("已登录：把令牌里的当前账号传给服务，原样返回新登录态")
    void switchIdentityShouldPassCurrentUserToService() {
        LoginResponse switched = new LoginResponse();
        when(currentUser.getId()).thenReturn(44L);
        when(authService.switchIdentity("dt_zhangming", 100L, 44L)).thenReturn(switched);

        ResponseEntity<ApiResponse<LoginResponse>> response = controller.switchIdentity(
                currentUser,
                new DingTalkAuthController.DingTalkSwitchIdentityRequest("dt_zhangming", 100L)
        );

        assertEquals(200, response.getStatusCodeValue());
        assertSame(switched, response.getBody().getData());
    }

    @Test
    @DisplayName("请求体不带钉钉号也放行：服务层以令牌里的账号为准")
    void switchIdentityShouldAllowBlankDingTalkUserId() {
        LoginResponse switched = new LoginResponse();
        when(currentUser.getId()).thenReturn(44L);
        when(authService.switchIdentity(null, 100L, 44L)).thenReturn(switched);

        ResponseEntity<ApiResponse<LoginResponse>> response = controller.switchIdentity(
                currentUser,
                new DingTalkAuthController.DingTalkSwitchIdentityRequest(null, 100L)
        );

        assertEquals(200, response.getStatusCodeValue());
        assertSame(switched, response.getBody().getData());
    }

    @Test
    @DisplayName("请求体校验：目标账号必填，钉钉号可空")
    void switchRequestShouldRequireTargetSysUserId() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        Set<ConstraintViolation<DingTalkAuthController.DingTalkSwitchIdentityRequest>> missingTarget =
                validator.validate(new DingTalkAuthController.DingTalkSwitchIdentityRequest("dt_zhangming", null));

        assertEquals(1, missingTarget.size());
        assertEquals("目标账号不能为空", missingTarget.iterator().next().getMessage());
        assertEquals(0, validator.validate(
                new DingTalkAuthController.DingTalkSwitchIdentityRequest(null, 100L)).size());
    }

    @Test
    @DisplayName("JSON 契约：identities 字段名与席位号按约定下发；请求体不带 dingTalkUserId 也能反序列化")
    void switchEndpointJsonContract() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        LoginResponse switched = new LoginResponse();
        switched.setUserId(100L);
        switched.setIdentities(List.of(
                new LoginResponse.IdentityDTO(44L, 35L, "战略发展部", "admin", List.of("STRATEGY_REPORTER"), 1, "张明"),
                new LoginResponse.IdentityDTO(100L, 44L, "教务处", "functional", List.of("COLLEGE_REVIEWER"), 2, "李红")
        ));
        String expected = "{\"userId\":100,\"identities\":["
                + "{\"sysUserId\":44,\"orgId\":35,\"orgName\":\"战略发展部\",\"orgType\":\"admin\","
                + "\"roles\":[\"STRATEGY_REPORTER\"],\"slot\":1,\"realName\":\"张明\"},"
                + "{\"sysUserId\":100,\"orgId\":44,\"orgName\":\"教务处\",\"orgType\":\"functional\","
                + "\"roles\":[\"COLLEGE_REVIEWER\"],\"slot\":2,\"realName\":\"李红\"}]}";
        JSONAssert.assertEquals(expected, mapper.writeValueAsString(switched), false);
        // 账号密码登录没填 identities：下发空数组而不是 null
        JSONAssert.assertEquals("{\"identities\":[]}", mapper.writeValueAsString(new LoginResponse()), false);

        DingTalkAuthController.DingTalkSwitchIdentityRequest withDingTalkId = mapper.readValue(
                "{\"dingTalkUserId\":\"dt_zhangming\",\"targetSysUserId\":100}",
                DingTalkAuthController.DingTalkSwitchIdentityRequest.class);
        DingTalkAuthController.DingTalkSwitchIdentityRequest withoutDingTalkId = mapper.readValue(
                "{\"targetSysUserId\":100}",
                DingTalkAuthController.DingTalkSwitchIdentityRequest.class);
        assertEquals("dt_zhangming", withDingTalkId.dingTalkUserId());
        assertEquals(100L, withDingTalkId.targetSysUserId());
        assertNull(withoutDingTalkId.dingTalkUserId());
        assertEquals(100L, withoutDingTalkId.targetSysUserId());
    }

    // ==================== 扫码登录入口 ====================

    @Test
    @DisplayName("扫码登录：把授权码传给服务层，原样返回登录态")
    void qrLoginShouldDelegateToService() {
        LoginResponse loggedIn = new LoginResponse();
        loggedIn.setUserId(44L);
        when(authService.loginByDingTalkQr("qr-auth-code-1")).thenReturn(loggedIn);

        ResponseEntity<ApiResponse<LoginResponse>> response = controller.qrLogin(
                new DingTalkAuthController.DingTalkQrLoginRequest("qr-auth-code-1")
        );

        assertEquals(200, response.getStatusCodeValue());
        assertSame(loggedIn, response.getBody().getData());
    }

    @Test
    @DisplayName("扫码登录：服务层抛 DINGTALK_UNBOUND 时原样上抛，交给全局异常处理")
    void qrLoginShouldPropagateUnboundError() {
        when(authService.loginByDingTalkQr("qr-auth-code-1"))
                .thenThrow(new AuthenticationException("DINGTALK_UNBOUND", "尚未开通本系统账号，请联系系统管理员开通"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> controller.qrLogin(new DingTalkAuthController.DingTalkQrLoginRequest("qr-auth-code-1"))
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
    }

    @Test
    @DisplayName("扫码登录请求体校验：授权码必填")
    void qrLoginRequestShouldRequireAuthCode() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        Set<ConstraintViolation<DingTalkAuthController.DingTalkQrLoginRequest>> blankCode =
                validator.validate(new DingTalkAuthController.DingTalkQrLoginRequest("  "));

        assertEquals(1, blankCode.size());
        assertEquals("扫码授权码不能为空", blankCode.iterator().next().getMessage());
        assertEquals(0, validator.validate(
                new DingTalkAuthController.DingTalkQrLoginRequest("qr-auth-code-1")).size());
    }

    @Test
    @DisplayName("状态接口：扫码字段按配置下发（corpId 齐备才亮）")
    void statusShouldExposeQrLoginFields() {
        when(dingTalkProperties.isEnabled()).thenReturn(true);
        when(dingTalkProperties.isConfigured()).thenReturn(true);
        when(dingTalkProperties.getCorpId()).thenReturn("ding123");
        when(dingTalkProperties.isQrLoginConfigured()).thenReturn(true);
        when(dingTalkProperties.resolveQrRedirectUri()).thenReturn("http://localhost:3500/login");
        when(dingTalkProperties.getAppKey()).thenReturn("ding-app-key");

        ResponseEntity<ApiResponse<Map<String, Object>>> response = controller.status();

        Map<String, Object> data = response.getBody().getData();
        assertEquals(Boolean.TRUE, data.get("enabled"));
        assertEquals(Boolean.TRUE, data.get("configured"));
        assertEquals(Boolean.TRUE, data.get("qrLoginEnabled"));
        assertEquals("http://localhost:3500/login", data.get("qrRedirectUri"));
        assertEquals("ding123", data.get("corpId"));
        assertEquals("ding-app-key", data.get("clientId"));
    }
}
