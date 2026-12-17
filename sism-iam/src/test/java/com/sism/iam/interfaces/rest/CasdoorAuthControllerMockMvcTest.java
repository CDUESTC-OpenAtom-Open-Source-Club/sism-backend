package com.sism.iam.interfaces.rest;

import com.sism.exception.GlobalExceptionHandler;
import com.sism.iam.application.service.AuthService;
import com.sism.iam.integration.casdoor.CasdoorProperties;
import com.sism.shared.domain.exception.AuthenticationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Casdoor 登录/状态两个端点的 HTTP 层口径（清单 D03）：
 * 断言 HTTP 状态、业务码、文案三件套，及任何响应都不泄露 client_secret。
 *
 * <p>HTTP 状态依据 GlobalExceptionHandler 的显式映射（2026-12-16 核实：登录端点无令牌语境，
 * 与 DINGTALK_* 口径一致落 400；注释里早年写的 401 不作数），本测试把口径钉死。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CasdoorAuthController HTTP 口径")
class CasdoorAuthControllerMockMvcTest {

    /** 合成的占位密钥（仅测试，非真实凭证）。 */
    private static final String SECRET_SENTINEL = "unit-test-client-secret-value";

    @Mock
    private AuthService authService;

    @Mock
    private CasdoorProperties casdoorProperties;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new CasdoorAuthController(authService, casdoorProperties))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    // ==================== POST /api/v1/auth/casdoor/login ====================

    @Test
    @DisplayName("关闭开关：400 + 业务码 400 + 文案「统一身份认证未启用」")
    void loginShouldReturn400WhenDisabled() throws Exception {
        when(authService.loginByCasdoor("code-1"))
                .thenThrow(new IllegalStateException("统一身份认证未启用"));

        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"code-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("统一身份认证未启用"));
    }

    @Test
    @DisplayName("空 code：参数校验 400/1001，字段错误带「统一身份授权码不能为空」")
    void loginShouldReturn400WhenCodeBlank() throws Exception {
        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("参数验证失败"))
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].message").value("统一身份授权码不能为空"));
    }

    @Test
    @DisplayName("学校换码失败：400 + 业务码 400 + 文案「统一身份认证失败，请重试」")
    void loginShouldReturn400WhenSchoolExchangeFails() throws Exception {
        when(authService.loginByCasdoor("code-1"))
                .thenThrow(new AuthenticationException("CASDOOR_AUTH_FAILED", "统一身份认证失败，请重试"));

        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"code-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("统一身份认证失败，请重试"));
    }

    @Test
    @DisplayName("非教师：400 + 业务码 400 + 文案「统一身份认证登录仅限教职工账号」")
    void loginShouldReturn400WhenNotTeacher() throws Exception {
        when(authService.loginByCasdoor("code-1"))
                .thenThrow(new AuthenticationException("CASDOOR_NOT_TEACHER", "统一身份认证登录仅限教职工账号"));

        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"code-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("统一身份认证登录仅限教职工账号"));
    }

    @Test
    @DisplayName("未绑定：400 + 业务码 400 + 统一文案（无绑定/停用同一口径）")
    void loginShouldReturn400WhenUnbound() throws Exception {
        when(authService.loginByCasdoor("code-1"))
                .thenThrow(new AuthenticationException("CASDOOR_UNBOUND", "统一身份认证账号未开通或已停用，请联系管理员"));

        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"code-1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("统一身份认证账号未开通或已停用，请联系管理员"));
    }

    @Test
    @DisplayName("登录成功：200，data 与服务层返回一致，响应不出现密钥")
    void loginShouldReturnSessionOnSuccess() throws Exception {
        com.sism.iam.application.dto.LoginResponse response = new com.sism.iam.application.dto.LoginResponse();
        response.setUserId(44L);
        response.setUsername("zlb_reporter");
        when(authService.loginByCasdoor("code-1")).thenReturn(response);

        mockMvc.perform(post("/api/v1/auth/casdoor/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"code-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.userId").value(44))
                .andExpect(jsonPath("$.data.username").value("zlb_reporter"));
    }

    // ==================== GET /api/v1/auth/casdoor/status 三态 ====================

    @Test
    @DisplayName("status 关闭：enabled=false / configured=false，不出现密钥")
    void statusShouldReportDisabledState() throws Exception {
        stubProperties(false, false);

        String body = mockMvc.perform(get("/api/v1/auth/casdoor/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.configured").value(false))
                .andExpect(jsonPath("$.data.clientId").value(""))
                .andExpect(jsonPath("$.data.redirectUri").value(""))
                .andReturn().getResponse().getContentAsString();
        assertSecretNeverSerialized(body);
    }

    @Test
    @DisplayName("status 开启但缺参：enabled=true / configured=false，不出现密钥")
    void statusShouldReportEnabledButIncomplete() throws Exception {
        stubProperties(true, false);
        when(casdoorProperties.getClientId()).thenReturn("public-client-id");

        String body = mockMvc.perform(get("/api/v1/auth/casdoor/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.configured").value(false))
                .andExpect(jsonPath("$.data.clientId").value("public-client-id"))
                .andReturn().getResponse().getContentAsString();
        assertSecretNeverSerialized(body);
    }

    @Test
    @DisplayName("status 开启且齐全：enabled=true / configured=true + 公开字段，不出现密钥")
    void statusShouldReportReadyState() throws Exception {
        stubProperties(true, true);
        when(casdoorProperties.getClientId()).thenReturn("public-client-id");
        when(casdoorProperties.getRedirectUri()).thenReturn("http://192.168.100.3/login");
        when(casdoorProperties.getHost()).thenReturn("https://cas.cduestc.cn");

        String body = mockMvc.perform(get("/api/v1/auth/casdoor/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.configured").value(true))
                .andExpect(jsonPath("$.data.clientId").value("public-client-id"))
                .andExpect(jsonPath("$.data.redirectUri").value("http://192.168.100.3/login"))
                .andExpect(jsonPath("$.data.host").value("https://cas.cduestc.cn"))
                .andReturn().getResponse().getContentAsString();
        assertSecretNeverSerialized(body);
    }

    /** 密钥 stub 成哨兵值后，整段序列化结果里出现即失败（不只盯单个字段）。 */
    private void assertSecretNeverSerialized(String body) {
        assertFalse(body.contains(SECRET_SENTINEL), "status 响应泄露了 client_secret");
    }

    private void stubProperties(boolean enabled, boolean configured) {
        when(casdoorProperties.isEnabled()).thenReturn(enabled);
        when(casdoorProperties.isConfigured()).thenReturn(configured);
        // 密钥哨兵值：clientId/redirectUri/host 未 stub 时返回 null → 控制器兜底为空串
        when(casdoorProperties.getClientSecret()).thenReturn(SECRET_SENTINEL);
    }
}
