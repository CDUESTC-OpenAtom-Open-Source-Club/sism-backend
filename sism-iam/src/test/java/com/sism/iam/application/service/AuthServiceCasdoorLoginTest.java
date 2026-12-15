package com.sism.iam.application.service;

import com.sism.iam.application.JwtTokenService;
import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.domain.user.User;
import com.sism.iam.domain.user.UserRepository;
import com.sism.iam.integration.casdoor.CasdoorApiException;
import com.sism.iam.integration.casdoor.CasdoorClient;
import com.sism.iam.integration.casdoor.CasdoorProperties;
import com.sism.iam.integration.casdoor.CasdoorUserBindingService;
import com.sism.iam.integration.casdoor.domain.CasdoorUserBinding;
import com.sism.iam.integration.dingtalk.DingTalkUserBindingService;
import com.sism.organization.domain.OrganizationRepository;
import com.sism.shared.audit.SecurityAuditRecorder;
import com.sism.shared.domain.exception.AuthenticationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 学校统一身份认证（Casdoor）登录：授权码 → 校内身份 → 手动绑定 → SISM 登录态。
 * 手动一对一映射（2026-12-15 拍板）：未绑定一律拒绝，绝不自动建号。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService Casdoor 统一身份登录")
class AuthServiceCasdoorLoginTest {

    private static final String AUTH_CODE = "casdoor-code-1";
    private static final String CASDOOR_SUB = "fa7128abdb5600000000cb12e966db97";
    private static final long EXPIRES_IN = 86400L;

    @Mock
    private UserRepository userRepository;

    @Mock
    private JwtTokenService jwtTokenService;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private LoginAttemptService loginAttemptService;

    @Mock
    private OrganizationRepository organizationRepository;

    @Mock
    private DingTalkUserBindingService dingTalkUserBindingService;

    @Mock
    private SecurityAuditRecorder securityAuditRecorder;

    @Mock
    private CasdoorClient casdoorClient;

    @Mock
    private CasdoorProperties casdoorProperties;

    @Mock
    private CasdoorUserBindingService casdoorUserBindingService;

    private AuthService authService;

    private final User user = user(44L, "zlb_reporter", 35L, "张明");
    private final CasdoorUserBinding binding = binding(44L, CASDOOR_SUB);

    @BeforeEach
    void setUp() {
        authService = new AuthService(
                userRepository,
                jwtTokenService,
                passwordEncoder,
                loginAttemptService,
                organizationRepository,
                dingTalkUserBindingService,
                securityAuditRecorder,
                casdoorClient,
                casdoorProperties,
                casdoorUserBindingService
        );
        lenient().when(jwtTokenService.getExpirationSeconds()).thenReturn(EXPIRES_IN);
    }

    @Test
    @DisplayName("集成未启用：直接拒绝，不发起任何学校侧调用")
    void rejectsWhenDisabled() {
        when(casdoorProperties.isEnabled()).thenReturn(false);

        IllegalStateException error = assertThrows(
                IllegalStateException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("统一身份认证未启用", error.getMessage());
    }

    @Test
    @DisplayName("授权码空白：IllegalArgumentException（400）")
    void rejectsBlankCode() {
        // 空码检查先于开关检查，无需 stub isEnabled（Mockito strict 模式会拒绝无用 stub）
        assertThrows(IllegalArgumentException.class, () -> authService.loginByCasdoor("  "));
    }

    @Test
    @DisplayName("换码/取身份失败：归一为 CASDOOR_AUTH_FAILED（401），不泄露学校侧细节")
    void mapsCasdoorFailureToAuthFailed() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenThrow(new CasdoorApiException("Casdoor HTTP 502"));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_AUTH_FAILED", error.getCode());
    }

    @Test
    @DisplayName("统一身份未绑定系统账号：CASDOOR_UNBOUND（401），手动映射不自动建号")
    void rejectsUnboundSub() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE)).thenReturn(casdoorUser());
        when(casdoorUserBindingService.resolveBySub(CASDOOR_SUB))
                .thenThrow(new AuthenticationException(
                        "CASDOOR_UNBOUND", "该统一身份账号未绑定系统账号，请联系管理员"));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_UNBOUND", error.getCode());
    }

    @Test
    @DisplayName("绑定存在：按绑定账号签发 SISM 登录态（账号/角色/令牌同账密登录）")
    void issuesSessionForBoundUser() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE)).thenReturn(casdoorUser());
        when(casdoorUserBindingService.resolveBySub(CASDOOR_SUB)).thenReturn(binding);
        stubUserAndToken();

        LoginResponse response = authService.loginByCasdoor(AUTH_CODE);

        assertEquals("zlb_reporter", response.getUsername());
        assertEquals("张明", response.getRealName());
        assertTrue(response.getAccessToken().startsWith("token-"));
    }

    private CasdoorClient.CasdoorUser casdoorUser() {
        return new CasdoorClient.CasdoorUser(
                CASDOOR_SUB, "2023001", "张明", "2023001", "zhang@cduestc.cn",
                "2023001", "", "战略发展部", List.of(), List.of());
    }

    private CasdoorUserBinding binding(Long sysUserId, String sub) {
        CasdoorUserBinding binding = new CasdoorUserBinding();
        binding.setSysUserId(sysUserId);
        binding.setCasdoorSub(sub);
        binding.setCasdoorUsername("2023001");
        binding.setCasdoorName("张明");
        binding.setCasdoorDw("战略发展部");
        return binding;
    }

    private void stubUserAndToken() {
        when(userRepository.findById(44L)).thenReturn(Optional.of(user));
        when(userRepository.findRoleCodesByUserId(44L)).thenReturn(List.of("ROLE_REPORTER"));
        when(userRepository.findPermissionCodesByUserId(44L)).thenReturn(List.of());
        when(jwtTokenService.generateToken(any(User.class), anyList()))
                .thenReturn("token-access");
        when(jwtTokenService.generateRefreshToken(any(User.class), anyList()))
                .thenReturn("token-refresh");
    }

    private User user(Long id, String username, Long orgId, String realName) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setOrgId(orgId);
        user.setRealName(realName);
        user.setIsActive(true);
        return user;
    }
}
