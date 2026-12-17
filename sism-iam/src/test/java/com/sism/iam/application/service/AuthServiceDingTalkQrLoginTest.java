package com.sism.iam.application.service;

import com.sism.iam.application.JwtTokenService;
import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.domain.user.User;
import com.sism.iam.domain.user.UserRepository;
import com.sism.iam.integration.casdoor.CasdoorClient;
import com.sism.iam.integration.casdoor.CasdoorProperties;
import com.sism.iam.integration.casdoor.CasdoorUserBindingService;
import com.sism.iam.integration.dingtalk.DingTalkUserBindingService;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBinding;
import com.sism.organization.domain.OrgType;
import com.sism.organization.domain.SysOrg;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 钉钉扫码登录：换码后的签发链路与免登一致（一号身份签令牌 + 全量 identities）。
 * 换码本身的异常分支在 DingTalkUserBindingServiceQrLoginTest，这里只 stub 绑定解析结果。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService 钉钉扫码登录")
class AuthServiceDingTalkQrLoginTest {

    private static final String QR_AUTH_CODE = "qr-auth-code-1";
    private static final String DINGTALK_USER = "dt_zhangming";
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

    private final User primary = user(44L, "zlb_reporter", 35L, "张明");
    private final User secondary = user(100L, "jwc_reviewer", 44L, "李红");
    private final DingTalkUserBinding primaryBinding = binding(44L, DINGTALK_USER);
    private final DingTalkUserBinding secondaryBinding = binding(100L, DINGTALK_USER);
    private final SysOrg strategyDept = org(35L, "战略发展部", OrgType.admin);
    private final SysOrg academicAffairs = org(44L, "教务处", OrgType.functional);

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
    @DisplayName("扫码登录成功：一号身份签令牌，identities 带出全部席位")
    void loginByDingTalkQrShouldIssueTokensForPrimaryWithAllIdentities() {
        when(dingTalkUserBindingService.resolveAllByQrAuthCode(QR_AUTH_CODE))
                .thenReturn(List.of(primaryBinding, secondaryBinding));
        stubIdentityLookupsForBoth();
        when(userRepository.findById(44L)).thenReturn(Optional.of(primary));
        stubTokens(primary, "STRATEGY_REPORTER");

        LoginResponse response = authService.loginByDingTalkQr(QR_AUTH_CODE);

        assertEquals(44L, response.getUserId());
        assertEquals("token-44", response.getAccessToken());
        assertEquals("refresh-44", response.getRefreshToken());
        assertEquals(35L, response.getUser().getOrgId());
        assertEquals(EXPIRES_IN, response.getExpiresIn());
        assertEquals(2, response.getIdentities().size());
        assertEquals(1, response.getIdentities().get(0).slot());
        assertEquals(44L, response.getIdentities().get(0).sysUserId());
        assertEquals("张明", response.getIdentities().get(0).realName());
        assertEquals(2, response.getIdentities().get(1).slot());
        assertEquals(100L, response.getIdentities().get(1).sysUserId());
        assertEquals("李红", response.getIdentities().get(1).realName());
        verify(jwtTokenService).generateToken(primary, List.of("STRATEGY_REPORTER"));
        verify(jwtTokenService, never()).generateToken(eq(secondary), anyList());
    }

    @Test
    @DisplayName("授权码为空：参数错误，不进换码")
    void loginByDingTalkQrShouldRejectBlankAuthCode() {
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> authService.loginByDingTalkQr(" ")
        );

        assertEquals("扫码授权码不能为空", exception.getMessage());
        verify(dingTalkUserBindingService, never()).resolveAllByQrAuthCode(anyString());
    }

    @Test
    @DisplayName("钉钉号未绑定任何系统账号：DINGTALK_UNBOUND 透传，不签发令牌")
    void loginByDingTalkQrShouldPropagateUnboundError() {
        when(dingTalkUserBindingService.resolveAllByQrAuthCode(QR_AUTH_CODE))
                .thenThrow(new AuthenticationException("DINGTALK_UNBOUND", "尚未开通本系统账号，请联系系统管理员开通"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.loginByDingTalkQr(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("换码失败：DINGTALK_QR_AUTH_FAILED 透传，不签发令牌")
    void loginByDingTalkQrShouldPropagateQrAuthFailure() {
        when(dingTalkUserBindingService.resolveAllByQrAuthCode(QR_AUTH_CODE))
                .thenThrow(new AuthenticationException("DINGTALK_QR_AUTH_FAILED", "扫码登录失败，请刷新二维码重试"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.loginByDingTalkQr(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_QR_AUTH_FAILED", exception.getCode());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("一号身份账号已停用：DINGTALK_UNBOUND，不签发令牌")
    void loginByDingTalkQrShouldRejectInactivePrimary() {
        primary.setIsActive(false);
        when(dingTalkUserBindingService.resolveAllByQrAuthCode(QR_AUTH_CODE))
                .thenReturn(List.of(primaryBinding, secondaryBinding));
        when(userRepository.findById(44L)).thenReturn(Optional.of(primary));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.loginByDingTalkQr(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        assertEquals("尚未开通本系统账号，请联系系统管理员开通", exception.getMessage());
        verifyNoTokenIssued();
    }

    // ==================== 夹具 ====================

    private void verifyNoTokenIssued() {
        verify(jwtTokenService, never()).generateToken(any(), anyList());
        verify(jwtTokenService, never()).generateRefreshToken(any(), anyList());
    }

    private void stubIdentityLookupsForBoth() {
        when(userRepository.findAllByIds(List.of(44L, 100L))).thenReturn(List.of(primary, secondary));
        when(userRepository.findRoleCodesByUserId(44L)).thenReturn(List.of("STRATEGY_REPORTER"));
        when(userRepository.findRoleCodesByUserId(100L)).thenReturn(List.of("COLLEGE_REVIEWER"));
        when(organizationRepository.findById(35L)).thenReturn(Optional.of(strategyDept));
        when(organizationRepository.findById(44L)).thenReturn(Optional.of(academicAffairs));
    }

    private void stubTokens(User user, String roleCode) {
        when(jwtTokenService.generateToken(user, List.of(roleCode))).thenReturn("token-" + user.getId());
        when(jwtTokenService.generateRefreshToken(user, List.of(roleCode))).thenReturn("refresh-" + user.getId());
    }

    private static User user(Long id, String username, Long orgId, String realName) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setRealName(realName);
        user.setPassword("encoded");
        user.setOrgId(orgId);
        user.setIsActive(true);
        return user;
    }

    private static DingTalkUserBinding binding(Long sysUserId, String dingTalkUserId) {
        DingTalkUserBinding binding = new DingTalkUserBinding();
        binding.setId(sysUserId);
        binding.setSysUserId(sysUserId);
        binding.setDingTalkUserId(dingTalkUserId);
        return binding;
    }

    private static SysOrg org(Long id, String name, OrgType type) {
        SysOrg org = SysOrg.create(name, type);
        org.setId(id);
        return org;
    }
}
