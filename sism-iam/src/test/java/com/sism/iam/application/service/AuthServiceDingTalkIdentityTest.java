package com.sism.iam.application.service;

import com.sism.iam.application.JwtTokenService;
import com.sism.iam.application.dto.LoginRequest;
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

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 钉钉多身份：一个钉钉号绑两个系统账号（一号=战略发展部 44 号，二号=教务处 100 号）。
 * 覆盖免登返回 identities、身份切换的签发与各类拒绝。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuthService 钉钉多身份（免登 identities + 身份切换）")
class AuthServiceDingTalkIdentityTest {

    private static final String DINGTALK_USER = "dt_zhangming";
    private static final String AUTH_CODE = "auth-code-1";
    private static final String STRATEGY_REPORTER = "STRATEGY_REPORTER";
    private static final String COLLEGE_REVIEWER = "COLLEGE_REVIEWER";
    private static final String PRIMARY_ACCOUNT = "zlb_reporter";
    private static final String PASSWORD = "secret123";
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

    // ==================== 免登：identities ====================

    @Test
    @DisplayName("免登返回两条身份，slot 为 1、2，登录账号是 slot=1")
    void loginByDingTalkShouldReturnBothIdentitiesWithSlots() {
        stubIdentityLookupsForBoth();
        stubUserById(primary);
        stubTokens(primary, STRATEGY_REPORTER);
        when(dingTalkUserBindingService.resolveAllByAuthCode(AUTH_CODE))
                .thenReturn(List.of(primaryBinding, secondaryBinding));

        LoginResponse response = authService.loginByDingTalk(AUTH_CODE);

        assertEquals(44L, response.getUserId());
        assertEquals("token-44", response.getAccessToken());
        List<LoginResponse.IdentityDTO> identities = response.getIdentities();
        assertEquals(2, identities.size());

        LoginResponse.IdentityDTO first = identities.get(0);
        assertEquals(1, first.slot());
        assertEquals(44L, first.sysUserId());
        assertEquals(35L, first.orgId());
        assertEquals("战略发展部", first.orgName());
        assertEquals("admin", first.orgType());
        assertEquals(List.of(STRATEGY_REPORTER), first.roles());
        assertEquals("张明", first.realName());

        LoginResponse.IdentityDTO second = identities.get(1);
        assertEquals(2, second.slot());
        assertEquals(100L, second.sysUserId());
        assertEquals(44L, second.orgId());
        assertEquals("教务处", second.orgName());
        assertEquals("functional", second.orgType());
        assertEquals(List.of(COLLEGE_REVIEWER), second.roles());
        assertEquals("李红", second.realName());

        // 当前登录账号必须是身份列表的第一个
        assertEquals(first.sysUserId(), response.getUserId());
        assertEquals(35L, response.getUser().getOrgId());
        assertEquals(EXPIRES_IN, response.getExpiresIn());
        verify(jwtTokenService).generateToken(primary, List.of(STRATEGY_REPORTER));
        verify(jwtTokenService, never()).generateToken(eq(secondary), anyList());
    }

    @Test
    @DisplayName("只有一个绑定时 identities 只有一条，slot=1")
    void loginByDingTalkShouldReturnSingleIdentityWhenOnlyOneBinding() {
        stubIdentityLookups(primary, STRATEGY_REPORTER, strategyDept);
        stubUserById(primary);
        stubTokens(primary, STRATEGY_REPORTER);
        when(dingTalkUserBindingService.resolveAllByAuthCode(AUTH_CODE))
                .thenReturn(List.of(primaryBinding));

        LoginResponse response = authService.loginByDingTalk(AUTH_CODE);

        assertEquals(1, response.getIdentities().size());
        assertEquals(44L, response.getIdentities().get(0).sysUserId());
        assertEquals(1, response.getIdentities().get(0).slot());
    }

    @Test
    @DisplayName("一号身份已停用时免登被拒（DINGTALK_UNBOUND），不签发令牌")
    void loginByDingTalkShouldRejectWhenPrimaryInactive() {
        primary.setIsActive(false);
        when(dingTalkUserBindingService.resolveAllByAuthCode(AUTH_CODE))
                .thenReturn(List.of(primaryBinding, secondaryBinding));
        when(userRepository.findById(44L)).thenReturn(Optional.of(primary));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.loginByDingTalk(AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("免登码为空直接拒绝")
    void loginByDingTalkShouldRejectBlankAuthCode() {
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> authService.loginByDingTalk(" ")
        );

        assertEquals("免登码不能为空", exception.getMessage());
        verify(dingTalkUserBindingService, never()).resolveAllByAuthCode(anyString());
    }

    // ==================== 切换：签发 ====================

    @Test
    @DisplayName("目标在绑定内：签发目标账号的新令牌，userId/orgId/roles 都是目标的")
    void switchIdentityShouldIssueTokensForTarget() {
        stubIdentityLookupsForBoth();
        stubUserById(primary, secondary);
        stubTokens(secondary, COLLEGE_REVIEWER);
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        LoginResponse response = authService.switchIdentity(DINGTALK_USER, 100L, 44L);

        assertEquals(100L, response.getUserId());
        assertEquals("jwc_reviewer", response.getUsername());
        assertEquals("token-100", response.getAccessToken());
        assertEquals("refresh-100", response.getRefreshToken());
        assertEquals(44L, response.getUser().getOrgId());
        assertEquals("教务处", response.getUser().getOrgName());
        assertEquals("functional", response.getUser().getOrgType());
        assertEquals(List.of(COLLEGE_REVIEWER), response.getUser().getRoles());
        verify(jwtTokenService).generateToken(secondary, List.of(COLLEGE_REVIEWER));
        verify(jwtTokenService).generateRefreshToken(secondary, List.of(COLLEGE_REVIEWER));
        verify(jwtTokenService, never()).generateToken(eq(primary), anyList());
    }

    @Test
    @DisplayName("切换后 identities 与登录时一致：仍是两条，席位号不随当前身份重排")
    void switchIdentityShouldKeepIdentitiesSameAsLogin() {
        stubIdentityLookupsForBoth();
        stubUserById(primary, secondary);
        stubTokens(primary, STRATEGY_REPORTER);
        stubTokens(secondary, COLLEGE_REVIEWER);
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);
        when(dingTalkUserBindingService.resolveAllByAuthCode(AUTH_CODE))
                .thenReturn(List.of(primaryBinding, secondaryBinding));

        LoginResponse atLogin = authService.loginByDingTalk(AUTH_CODE);
        LoginResponse afterSwitch = authService.switchIdentity(DINGTALK_USER, 100L, 44L);

        assertEquals(atLogin.getIdentities(), afterSwitch.getIdentities());
        assertEquals(2, afterSwitch.getIdentities().size());
        assertEquals(44L, afterSwitch.getIdentities().get(0).sysUserId());
        assertEquals(1, afterSwitch.getIdentities().get(0).slot());
        assertEquals(100L, afterSwitch.getIdentities().get(1).sysUserId());
        assertEquals(2, afterSwitch.getIdentities().get(1).slot());
        assertEquals(100L, afterSwitch.getUserId());
    }

    @Test
    @DisplayName("旧令牌不拉黑：切换过程不碰黑名单，新旧令牌并存")
    void switchIdentityShouldNotBlacklistOldToken() {
        stubIdentityLookupsForBoth();
        stubUserById(primary, secondary);
        stubTokens(secondary, COLLEGE_REVIEWER);
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        authService.switchIdentity(DINGTALK_USER, 100L, 44L);

        verify(jwtTokenService, never()).blacklistToken(any());
        verify(jwtTokenService, never()).refreshToken(anyString());
    }

    @Test
    @DisplayName("切回一号身份同样重新签发")
    void switchIdentityShouldSwitchBackToPrimary() {
        stubIdentityLookupsForBoth();
        stubUserById(primary, secondary);
        stubTokens(primary, STRATEGY_REPORTER);
        stubCurrentBinding(100L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        LoginResponse response = authService.switchIdentity(null, 44L, 100L);

        assertEquals(44L, response.getUserId());
        assertEquals("token-44", response.getAccessToken());
        assertEquals(35L, response.getUser().getOrgId());
        assertEquals(2, response.getIdentities().size());
    }

    @Test
    @DisplayName("请求体不带钉钉号：以令牌里的当前账号为准")
    void switchIdentityShouldDeriveDingTalkAccountWhenRequestIdIsBlank() {
        stubIdentityLookupsForBoth();
        stubUserById(primary, secondary);
        stubTokens(secondary, COLLEGE_REVIEWER);
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        LoginResponse response = authService.switchIdentity("  ", 100L, 44L);

        assertEquals(100L, response.getUserId());
        verify(dingTalkUserBindingService).findAllByDingTalkUserId(DINGTALK_USER);
    }

    // ==================== 切换：拒绝 ====================

    @Test
    @DisplayName("目标不在绑定内：抛 IDENTITY_NOT_ALLOWED，不签发令牌")
    void switchIdentityShouldRejectTargetOutsideBindings() {
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(DINGTALK_USER, 999L, 44L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", exception.getCode());
        assertEquals("身份不属于当前钉钉账号", exception.getMessage());
        verifyNoTokenIssued();
        verify(userRepository, never()).findById(999L);
    }

    @Test
    @DisplayName("目标账号 is_active=false：拒绝，不签发令牌")
    void switchIdentityShouldRejectInactiveTarget() {
        secondary.setIsActive(false);
        stubCurrentBinding(44L, DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);
        when(userRepository.findById(100L)).thenReturn(Optional.of(secondary));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(DINGTALK_USER, 100L, 44L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", exception.getCode());
        assertEquals("目标身份已停用，请联系管理员", exception.getMessage());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("当前登录身份没绑钉钉（账号密码登录的账号）：拒绝")
    void switchIdentityShouldRejectCallerWithoutDingTalkBinding() {
        when(dingTalkUserBindingService.findBySysUserId(55L)).thenReturn(Optional.empty());

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(DINGTALK_USER, 100L, 55L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", exception.getCode());
        assertEquals("身份不属于当前钉钉账号", exception.getMessage());
        verify(dingTalkUserBindingService, never()).findAllByDingTalkUserId(anyString());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("已登录的他人账号想切到别人的席位：拒绝（横向越权）")
    void switchIdentityShouldRejectCallerBoundToAnotherDingTalkAccount() {
        DingTalkUserBinding outsider = binding(55L, "dt_someone_else");
        when(dingTalkUserBindingService.findBySysUserId(55L)).thenReturn(Optional.of(outsider));
        when(dingTalkUserBindingService.findAllByDingTalkUserId("dt_someone_else"))
                .thenReturn(List.of(outsider));

        // 请求体只报目标账号（钉钉号不报，或报自己的），都只会在调用方自己的绑定里找目标
        AuthenticationException withoutDingTalkId = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(null, 100L, 55L)
        );
        AuthenticationException withOwnDingTalkId = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity("dt_someone_else", 100L, 55L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", withoutDingTalkId.getCode());
        assertEquals("IDENTITY_NOT_ALLOWED", withOwnDingTalkId.getCode());
        verify(dingTalkUserBindingService, never()).findAllByDingTalkUserId(DINGTALK_USER);
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("请求体钉钉号与当前登录身份不一致：拒绝")
    void switchIdentityShouldRejectMismatchedDingTalkUserIdInRequest() {
        stubCurrentBinding(44L, DINGTALK_USER);

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity("dt_someone_else", 100L, 44L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", exception.getCode());
        verify(dingTalkUserBindingService, never()).findAllByDingTalkUserId(anyString());
        verifyNoTokenIssued();
    }

    @Test
    @DisplayName("没有当前登录身份或目标账号：拒绝")
    void switchIdentityShouldRejectMissingCurrentUserOrTarget() {
        AuthenticationException noCurrent = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(DINGTALK_USER, 100L, null)
        );
        AuthenticationException noTarget = assertThrows(
                AuthenticationException.class,
                () -> authService.switchIdentity(DINGTALK_USER, null, 44L)
        );

        assertEquals("IDENTITY_NOT_ALLOWED", noCurrent.getCode());
        assertEquals("IDENTITY_NOT_ALLOWED", noTarget.getCode());
        verify(dingTalkUserBindingService, never()).findBySysUserId(anyLong());
        verifyNoTokenIssued();
    }

    // ==================== 账号密码登录：identities ====================

    @Test
    @DisplayName("账号密码登录的 DTO 默认 identities 是空列表（不是 null）")
    void passwordLoginShouldLeaveIdentitiesEmpty() {
        LoginResponse response = LoginResponse.fromUser(primary, "t", "r", EXPIRES_IN);

        assertNotNull(response.getIdentities());
        assertTrue(response.getIdentities().isEmpty());
    }

    @Test
    @DisplayName("绑定钉钉的账号走密码登录：identities 带出全部身份，slot 正确")
    void passwordLoginShouldReturnIdentitiesWhenDingTalkBound() {
        stubIdentityLookupsForBoth();
        stubTokens(primary, STRATEGY_REPORTER);
        when(passwordEncoder.matches(PASSWORD, "encoded")).thenReturn(true);
        when(userRepository.findByUsername(PRIMARY_ACCOUNT)).thenReturn(Optional.of(primary));
        when(userRepository.findPermissionCodesByUserId(primary.getId())).thenReturn(List.of());
        stubCurrentBinding(primary.getId(), DINGTALK_USER);
        stubBindingsOf(DINGTALK_USER, primaryBinding, secondaryBinding);

        LoginResponse response = authService.login(passwordLogin(PRIMARY_ACCOUNT));

        assertEquals(44L, response.getUserId());
        assertEquals("token-44", response.getAccessToken());
        assertEquals(2, response.getIdentities().size());
        assertEquals(1, response.getIdentities().get(0).slot());
        assertEquals(44L, response.getIdentities().get(0).sysUserId());
        assertEquals(List.of(STRATEGY_REPORTER), response.getIdentities().get(0).roles());
        assertEquals("张明", response.getIdentities().get(0).realName());
        assertEquals(2, response.getIdentities().get(1).slot());
        assertEquals(100L, response.getIdentities().get(1).sysUserId());
        assertEquals(List.of(COLLEGE_REVIEWER), response.getIdentities().get(1).roles());
        assertEquals("李红", response.getIdentities().get(1).realName());
    }

    @Test
    @DisplayName("未绑定钉钉的账号走密码登录：identities 保持空列表")
    void passwordLoginShouldReturnEmptyIdentitiesWhenDingTalkUnbound() {
        User unbound = user(55L, "plain_user", null, "王五");
        when(passwordEncoder.matches(PASSWORD, "encoded")).thenReturn(true);
        when(userRepository.findByUsername("plain_user")).thenReturn(Optional.of(unbound));
        when(userRepository.findRoleCodesByUserId(55L)).thenReturn(List.of());
        when(userRepository.findPermissionCodesByUserId(55L)).thenReturn(List.of());
        when(dingTalkUserBindingService.findBySysUserId(55L)).thenReturn(Optional.empty());

        LoginResponse response = authService.login(passwordLogin("plain_user"));

        assertEquals(55L, response.getUserId());
        assertNotNull(response.getIdentities());
        assertTrue(response.getIdentities().isEmpty());
        verify(dingTalkUserBindingService, never()).findAllByDingTalkUserId(anyString());
    }

    // ==================== 夹具 ====================

    private void verifyNoTokenIssued() {
        verify(jwtTokenService, never()).generateToken(any(), anyList());
        verify(jwtTokenService, never()).generateRefreshToken(any(), anyList());
    }

    private void stubCurrentBinding(Long sysUserId, String dingTalkUserId) {
        when(dingTalkUserBindingService.findBySysUserId(sysUserId))
                .thenReturn(Optional.of(binding(sysUserId, dingTalkUserId)));
    }

    private void stubBindingsOf(String dingTalkUserId, DingTalkUserBinding... bindings) {
        when(dingTalkUserBindingService.findAllByDingTalkUserId(dingTalkUserId))
                .thenReturn(List.of(bindings));
    }

    /** 两条身份都要查账号、角色、部门（toIdentities 批量查账号，角色/部门逐身份查）。 */
    private void stubIdentityLookupsForBoth() {
        stubIdentityAccountLookup(primary, secondary);
        stubIdentityRolesAndOrg(primary, STRATEGY_REPORTER, strategyDept);
        stubIdentityRolesAndOrg(secondary, COLLEGE_REVIEWER, academicAffairs);
    }

    private void stubIdentityLookups(User user, String roleCode, SysOrg org) {
        stubIdentityAccountLookup(user);
        stubIdentityRolesAndOrg(user, roleCode, org);
    }

    private void stubIdentityAccountLookup(User... users) {
        List<Long> ids = Arrays.stream(users).map(User::getId).toList();
        when(userRepository.findAllByIds(ids)).thenReturn(List.of(users));
    }

    /** 免登取当前账号、切换查目标/当前账号走的是单查 findById，与 toIdentities 的批量查分开。 */
    private void stubUserById(User... users) {
        for (User user : users) {
            when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
        }
    }

    private void stubIdentityRolesAndOrg(User user, String roleCode, SysOrg org) {
        when(userRepository.findRoleCodesByUserId(user.getId())).thenReturn(List.of(roleCode));
        when(organizationRepository.findById(user.getOrgId())).thenReturn(Optional.of(org));
    }

    private void stubTokens(User user, String roleCode) {
        when(jwtTokenService.generateToken(user, List.of(roleCode))).thenReturn("token-" + user.getId());
        when(jwtTokenService.generateRefreshToken(user, List.of(roleCode))).thenReturn("refresh-" + user.getId());
    }

    private static LoginRequest passwordLogin(String account) {
        LoginRequest request = new LoginRequest();
        request.setAccount(account);
        request.setPassword(PASSWORD);
        return request;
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
