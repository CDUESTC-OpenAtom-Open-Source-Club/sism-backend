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
import com.sism.organization.domain.SysOrg;
import com.sism.shared.audit.SecurityAuditRecorder;
import com.sism.shared.domain.exception.AuthenticationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * 学校统一身份认证（Casdoor）登录：授权码 → 校内身份 → 教师准入 → 手动绑定 → SISM 登录态。
 * 手动一对一映射（2026-12-15 拍板）：未绑定一律拒绝，绝不自动建号；
 * 教师准入（清单 D02）：groups 完整元素精确匹配教师组才放行；
 * 错误口径（清单 D03）：无绑定/账号不存在/停用统一 CASDOOR_UNBOUND，与钉钉码彻底分开。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("AuthService Casdoor 统一身份登录")
class AuthServiceCasdoorLoginTest {

    private static final String AUTH_CODE = "casdoor-code-1";
    private static final String CASDOOR_SUB = "fa7128abdb5600000000cb12e966db97";
    private static final String TEACHER_GROUP = "cduestc/cduestc_teacher";
    private static final String STUDENT_GROUP = "cduestc/cduestc_student";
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
        lenient().when(casdoorProperties.getTeacherGroup()).thenReturn(TEACHER_GROUP);
        lenient().when(organizationRepository.findById(35L)).thenReturn(Optional.of(organization()));
    }

    @Test
    @DisplayName("集成未启用：直接拒绝，不发起任何学校侧调用")
    void rejectsWhenDisabled() {
        when(casdoorProperties.isEnabled()).thenReturn(false);

        IllegalStateException error = assertThrows(
                IllegalStateException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("统一身份认证未启用", error.getMessage());
        verify(casdoorClient, never()).authorizeAndFetchUser(anyString());
    }

    @Test
    @DisplayName("授权码空白：IllegalArgumentException（400），开关检查之前")
    void rejectsBlankCode() {
        assertThrows(IllegalArgumentException.class, () -> authService.loginByCasdoor("  "));
        verify(casdoorClient, never()).authorizeAndFetchUser(anyString());
    }

    @Test
    @DisplayName("换码/取身份失败：归一为 CASDOOR_AUTH_FAILED（400/400），不泄露学校侧细节")
    void mapsCasdoorFailureToAuthFailed() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenThrow(new CasdoorApiException("Casdoor HTTP 502"));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_AUTH_FAILED", error.getCode());
        assertEquals("统一身份认证失败，请重试", error.getMessage());
    }

    @Test
    @DisplayName("教师+已预绑+启用：签发登录态，组织/角色/权限全部取自本地（学校侧字段仅留档）")
    void issuesSessionForBoundTeacherUsingLocalAuthorizationOnly() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        // 学校侧 dw/roles/permissions 与本地完全不同：不得渗入本地授权
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE)).thenReturn(casdoorUser(
                CASDOOR_SUB, TEACHER_GROUP, "计算机学院", "school_root", "user:*"));
        when(casdoorUserBindingService.resolveBySub(eq(CASDOOR_SUB), any(CasdoorClient.CasdoorUser.class)))
                .thenReturn(binding);
        stubUserAndToken();

        LoginResponse response = authService.loginByCasdoor(AUTH_CODE);

        assertEquals("zlb_reporter", response.getUsername());
        assertEquals("张明", response.getRealName());
        assertTrue(response.getAccessToken().startsWith("token-"));
        // 组织来自本地 sys_org（35L → 战略发展部），不是学校侧 dw「计算机学院」
        assertEquals("战略发展部", response.getUser().getOrgName());
        // 角色来自本地 sys_user_role，不是学校侧 roles
        assertEquals(List.of("ROLE_REPORTER"), response.getUser().getRoles());
        // 权限来自本地「角色 + 组织作用域」计算，不是学校侧 permissions
        assertEquals(List.of("strategy:report:submit"), response.getUser().getPermissions());
    }

    @Test
    @DisplayName("自定义教师组配置：按配置值匹配（app.casdoor.teacher-group 生效）")
    void honorsCustomTeacherGroupConfig() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorProperties.getTeacherGroup()).thenReturn("school/staff");
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenReturn(casdoorUser(CASDOOR_SUB, "school/staff", "战略发展部", "", ""));
        when(casdoorUserBindingService.resolveBySub(eq(CASDOOR_SUB), any(CasdoorClient.CasdoorUser.class)))
                .thenReturn(binding);
        stubUserAndToken();

        LoginResponse response = authService.loginByCasdoor(AUTH_CODE);
        assertEquals("zlb_reporter", response.getUsername());
    }

    @Test
    @DisplayName("仅学生组：CASDOOR_NOT_TEACHER，不查绑定、不建号、不写库")
    void rejectsStudentOnlyAsNotTeacher() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenReturn(casdoorUser(CASDOOR_SUB, STUDENT_GROUP, "计算机学院", "", ""));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_NOT_TEACHER", error.getCode());
        assertEquals("统一身份认证登录仅限教职工账号", error.getMessage());
        verify(casdoorUserBindingService, never()).resolveBySub(anyString(), any());
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("空组数组：CASDOOR_NOT_TEACHER")
    void rejectsEmptyGroupsAsNotTeacher() {
        assertNotTeacherWith(casdoorUser(CASDOOR_SUB, null, "", "", ""));
    }

    @Test
    @DisplayName("未知组（groups 缺失解析为空 / 无教师组）：CASDOOR_NOT_TEACHER")
    void rejectsUnknownGroupsAsNotTeacher() {
        assertNotTeacherWith(casdoorUser(CASDOOR_SUB, "cduestc/alumni", "", "", ""));
    }

    @Test
    @DisplayName("教师组近似写法（大小写不同）：不放行")
    void rejectsCaseVariantTeacherGroup() {
        assertNotTeacherWith(casdoorUser(CASDOOR_SUB, "CDUESTC/CDUESTC_TEACHER", "", "", ""));
    }

    @Test
    @DisplayName("教师组但未预绑定：CASDOOR_UNBOUND（统一文案），手动映射不自动建号")
    void rejectsUnboundTeacherSub() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenReturn(casdoorUser(CASDOOR_SUB, TEACHER_GROUP, "战略发展部", "2023001", ""));
        when(casdoorUserBindingService.resolveBySub(eq(CASDOOR_SUB), any(CasdoorClient.CasdoorUser.class)))
                .thenThrow(new AuthenticationException(
                        "CASDOOR_UNBOUND", CasdoorUserBindingService.UNBOUND_MESSAGE));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_UNBOUND", error.getCode());
        assertEquals("统一身份认证账号未开通或已停用，请联系管理员", error.getMessage());
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("已绑定但本地账号停用：CASDOOR_UNBOUND，绝不落 DINGTALK_* 码")
    void rejectsDisabledLocalUserWithCasdoorCode() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenReturn(casdoorUser(CASDOOR_SUB, TEACHER_GROUP, "战略发展部", "2023001", ""));
        when(casdoorUserBindingService.resolveBySub(eq(CASDOOR_SUB), any(CasdoorClient.CasdoorUser.class)))
                .thenReturn(binding);
        User disabled = user(44L, "zlb_reporter", 35L, "张明");
        disabled.setIsActive(false);
        when(userRepository.findById(44L)).thenReturn(Optional.of(disabled));

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_UNBOUND", error.getCode());
        assertFalse(error.getCode().startsWith("DINGTALK"));
        assertEquals("统一身份认证账号未开通或已停用，请联系管理员", error.getMessage());
    }

    @Test
    @DisplayName("已绑定但本地账号被删除：同样 CASDOOR_UNBOUND")
    void rejectsDeletedLocalUserWithCasdoorCode() {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE))
                .thenReturn(casdoorUser(CASDOOR_SUB, TEACHER_GROUP, "战略发展部", "2023001", ""));
        when(casdoorUserBindingService.resolveBySub(eq(CASDOOR_SUB), any(CasdoorClient.CasdoorUser.class)))
                .thenReturn(binding);
        when(userRepository.findById(44L)).thenReturn(Optional.empty());

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_UNBOUND", error.getCode());
        assertFalse(error.getCode().startsWith("DINGTALK"));
    }

    private void assertNotTeacherWith(CasdoorClient.CasdoorUser casdoorUser) {
        when(casdoorProperties.isEnabled()).thenReturn(true);
        when(casdoorClient.authorizeAndFetchUser(AUTH_CODE)).thenReturn(casdoorUser);

        AuthenticationException error = assertThrows(
                AuthenticationException.class, () -> authService.loginByCasdoor(AUTH_CODE));
        assertEquals("CASDOOR_NOT_TEACHER", error.getCode());
        assertEquals("统一身份认证登录仅限教职工账号", error.getMessage());
        verify(casdoorUserBindingService, never()).resolveBySub(anyString(), any());
    }

    private CasdoorClient.CasdoorUser casdoorUser(
            String sub, String group, String dw, String roles, String permissions) {
        return new CasdoorClient.CasdoorUser(
                sub, "2023001", "张明", "2023001", "zhang@cduestc.cn",
                "2023001", "", dw,
                group == null ? List.of() : List.of(group),
                roles == null ? List.of() : List.of(roles));
        // 注意：permissions 是学校保留字段，CasdoorUser 不携带（客户端不解析），
        // 本地权限以 userRepository.findPermissionCodesByUserId 的返回为准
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
        when(userRepository.findPermissionCodesByUserId(44L)).thenReturn(List.of("strategy:report:submit"));
        when(jwtTokenService.generateToken(any(User.class), anyList()))
                .thenReturn("token-access");
        when(jwtTokenService.generateRefreshToken(any(User.class), anyList()))
                .thenReturn("token-refresh");
    }

    private SysOrg organization() {
        SysOrg organization = new SysOrg();
        organization.setId(35L);
        organization.setName("战略发展部");
        organization.setType(com.sism.organization.domain.OrgType.functional);
        return organization;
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
