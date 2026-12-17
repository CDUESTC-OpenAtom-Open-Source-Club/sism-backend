package com.sism.iam.application.service;

import com.sism.iam.application.JwtTokenService;
import com.sism.iam.application.dto.LoginRequest;
import com.sism.iam.application.dto.LoginResponse;
import com.sism.iam.domain.user.User;
import com.sism.iam.domain.user.UserRepository;
import com.sism.iam.domain.user.UsernamePolicy;
import com.sism.iam.integration.casdoor.CasdoorApiException;
import com.sism.iam.integration.casdoor.CasdoorClient;
import com.sism.iam.integration.casdoor.CasdoorProperties;
import com.sism.iam.integration.casdoor.CasdoorTeacherGate;
import com.sism.iam.integration.casdoor.CasdoorUserBindingService;
import com.sism.iam.integration.casdoor.domain.CasdoorUserBinding;
import com.sism.iam.integration.dingtalk.DingTalkUserBindingService;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBinding;
import com.sism.organization.domain.OrganizationRepository;
import com.sism.organization.domain.SysOrg;
import com.sism.shared.audit.SecurityAuditRecorder;
import com.sism.shared.domain.exception.AuthenticationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AuthService - 认证服务
 * 处理用户登录、注册等认证逻辑
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    /** 钉钉多身份切换被拒绝的业务码，GlobalExceptionHandler 映射为 HTTP 403。 */
    private static final String IDENTITY_NOT_ALLOWED = "IDENTITY_NOT_ALLOWED";

    private final UserRepository userRepository;
    private final JwtTokenService jwtTokenService;
    private final PasswordEncoder passwordEncoder;
    private final LoginAttemptService loginAttemptService;
    private final OrganizationRepository organizationRepository;
    private final DingTalkUserBindingService dingTalkUserBindingService;
    /** 等保安全审计（批次1）：登录成功/失败/登出落 audit_log；写入失败由其内部吞掉，不阻断认证 */
    private final SecurityAuditRecorder securityAuditRecorder;
    /** 学校统一身份认证（Casdoor）三件套：配置开关 / OAuth2 客户端 / 手动绑定解析 */
    private final CasdoorClient casdoorClient;
    private final CasdoorProperties casdoorProperties;
    private final CasdoorUserBindingService casdoorUserBindingService;

    /**
     * 用户登录
     */
    @Transactional(readOnly = true)
    public LoginResponse login(LoginRequest request) {
        String account = ContactInfoPolicy.normalizeAccount(request.getAccount());
        if (account == null) {
            throw new IllegalArgumentException("请输入账号");
        }
        if (request.getPassword() == null || request.getPassword().isBlank()) {
            throw new IllegalArgumentException("请输入密码");
        }

        String clientKey = "global";
        loginAttemptService.assertNotBlocked(account, clientKey);

        User user = findUserByAccount(account)
                .orElseThrow(() -> {
                    // 等保批次3a：账号不存在的失败尝试也计数（DB 无行可写，服务内部走内存兜底）；
                    // 等保安全审计：entity_id=0、actor 置空（约定见 V109）
                    loginAttemptService.recordFailure(account, clientKey);
                    securityAuditRecorder.recordLoginFailure(null, account, "INVALID_CREDENTIALS");
                    return new AuthenticationException("INVALID_CREDENTIALS", "用户名或密码错误");
                });

        if (!passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            loginAttemptService.recordFailure(account, clientKey);
            securityAuditRecorder.recordLoginFailure(user.getId(), account, "INVALID_CREDENTIALS");
            throw new AuthenticationException("INVALID_CREDENTIALS", "用户名或密码错误");
        }

        if (!user.getIsActive()) {
            securityAuditRecorder.recordLoginFailure(user.getId(), account, "USER_DISABLED");
            throw new AuthenticationException("USER_DISABLED", "账号已被禁用，请联系管理员");
        }

        loginAttemptService.recordSuccess(account, clientKey);
        securityAuditRecorder.recordLoginSuccess(user.getId(), account);

        List<String> roleCodes = userRepository.findRoleCodesByUserId(user.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(user.getId());

        String accessToken = jwtTokenService.generateToken(user, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(user, roleCodes);
        var organization = organizationRepository.findById(user.getOrgId()).orElse(null);

        LoginResponse response = LoginResponse.fromUser(
                user,
                roleCodes,
                organization != null ? organization.getName() : null,
                organization != null ? organization.getType().name() : null,
                permissions,
                accessToken,
                refreshToken,
                jwtTokenService.getExpirationSeconds()
        );
        fillIdentitiesIfBound(user.getId(), response);
        return response;
    }

    /**
     * 强制改密（等保批次3a）：只接受改密专用短令牌（scope=password-change），业务令牌
     * 与 refresh 令牌一律拒绝。改密成功后清除 must_change_password、刷新
     * password_changed_at、递增 tokenVersion（旧令牌全部失效）、拉黑改密令牌、
     * 落审计（UPDATE/USER，reason=password-change type=force-change），并签发正常业务令牌。
     */
    @Transactional
    public LoginResponse forceChangePassword(String changePasswordToken, String newPassword) {
        Long userId;
        try {
            userId = jwtTokenService.validateChangePasswordToken(changePasswordToken);
        } catch (IllegalArgumentException e) {
            throw new AuthenticationException("AUTHENTICATION_FAILED", "改密令牌无效或已过期，请重新登录");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new AuthenticationException("AUTHENTICATION_FAILED", "改密令牌无效或已过期，请重新登录"));
        if (!user.getIsActive()) {
            throw new AuthenticationException("USER_DISABLED", "账号已被禁用，请联系管理员");
        }
        PasswordPolicy.validateLength(newPassword);

        user.setPassword(passwordEncoder.encode(newPassword));
        user.setMustChangePassword(false);
        user.setPasswordChangedAt(LocalDateTime.now());
        user.setTokenVersion(user.getTokenVersion() == null ? 1L : user.getTokenVersion() + 1L);
        user.setUpdatedAt(LocalDateTime.now());
        user = userRepository.save(user);

        jwtTokenService.blacklistToken(changePasswordToken);
        securityAuditRecorder.recordPasswordChange(user.getId(), "force-change");

        List<String> roleCodes = userRepository.findRoleCodesByUserId(user.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(user.getId());
        String accessToken = jwtTokenService.generateToken(user, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(user, roleCodes);

        LoginResponse response = buildLoginResponse(user, roleCodes, permissions, accessToken, refreshToken);
        fillIdentitiesIfBound(user.getId(), response);
        return response;
    }

    /**
     * 钉钉免登：免登码换取钉钉用户，按手机号自动绑定既有账号并签发本系统令牌。
     * 方案A：不自动注册，未匹配到账号时直接拒绝。
     * 多身份：登录的永远是一号身份（identities 里 slot=1 的那条），identities 带出该钉钉号的全部身份。
     */
    @Transactional
    public LoginResponse loginByDingTalk(String authCode) {
        if (authCode == null || authCode.isBlank()) {
            throw new IllegalArgumentException("免登码不能为空");
        }

        List<DingTalkUserBinding> bindings = dingTalkUserBindingService.resolveAllByAuthCode(authCode);
        User user = loadActiveUser(bindings.get(0).getSysUserId());

        List<String> roleCodes = userRepository.findRoleCodesByUserId(user.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(user.getId());
        String accessToken = jwtTokenService.generateToken(user, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(user, roleCodes);

        LoginResponse response = buildLoginResponse(user, roleCodes, permissions, accessToken, refreshToken);
        response.setIdentities(toIdentities(bindings));
        return response;
    }

    /**
     * 钉钉扫码登录（原型）：电脑浏览器扫码拿到的授权码换取本系统登录态。
     *
     * <p>与免登的差别只在换码环节——免登是钉钉容器内的 JSAPI 免登码（企业内 userid），
     * 扫码是企业外 SNS 临时授权码（unionId → userid）。换到绑定之后的流程完全一样：
     * 取一号身份的账号、签令牌、带出该钉钉号的全部 identities，因此多身份切换自动生效。
     *
     * <p>异常语义：
     * <ul>
     *   <li>authCode 空白 → IllegalArgumentException（400）</li>
     *   <li>集成未启用 → IllegalStateException（400，「钉钉集成未启用」）</li>
     *   <li>授权码无效 / 换码失败 / 钉钉接口不可用 → DINGTALK_QR_AUTH_FAILED（401）</li>
     *   <li>该钉钉号没有绑定任何系统账号 → DINGTALK_UNBOUND（401）</li>
     *   <li>一号身份账号被停用 → DINGTALK_UNBOUND（401）</li>
     * </ul>
     */
    @Transactional
    public LoginResponse loginByDingTalkQr(String authCode) {
        if (authCode == null || authCode.isBlank()) {
            throw new IllegalArgumentException("扫码授权码不能为空");
        }

        List<DingTalkUserBinding> bindings = dingTalkUserBindingService.resolveAllByQrAuthCode(authCode);
        User user = loadActiveUser(bindings.get(0).getSysUserId());

        List<String> roleCodes = userRepository.findRoleCodesByUserId(user.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(user.getId());
        String accessToken = jwtTokenService.generateToken(user, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(user, roleCodes);

        LoginResponse response = buildLoginResponse(user, roleCodes, permissions, accessToken, refreshToken);
        response.setIdentities(toIdentities(bindings));
        return response;
    }

    /**
     * 学校统一身份认证（Casdoor）登录：授权码换取校内身份，按手动绑定的系统账号签发本系统令牌。
     *
     * <p>映射策略（2026-12-15 拍板）：手动一对一——绑定行由管理员预先维护，
     * 未绑定的统一身份一律拒绝（CASDOOR_UNBOUND），绝不自动建号。
     * 教师准入（清单 D02）：groups 完整元素精确匹配教师组才放行，非教师一律拒绝（CASDOOR_NOT_TEACHER）；
     * 学校侧 dw/roles/permissions/xh 不参与判定，本地组织、角色、权限全部取自 SISM。
     *
     * <p>异常语义（HTTP 状态由 GlobalExceptionHandler 显式映射，2026-12-16 清单 D03 核实：
     * 与 DINGTALK_* 口径一致落 400，注释里早年写的 401 不作数）：
     * <ul>
     *   <li>code 空白 → IllegalArgumentException（400/1001）</li>
     *   <li>集成未启用 → IllegalStateException（400/400，「统一身份认证未启用」）</li>
     *   <li>换码失败 / userinfo 失败 / 学校服务不可达 → CASDOOR_AUTH_FAILED（400/400）</li>
     *   <li>非教师组身份 → CASDOOR_NOT_TEACHER（400/400，「统一身份认证登录仅限教职工账号」）</li>
     *   <li>未绑定 / 本地账号不存在 / 本地账号停用 → CASDOOR_UNBOUND（400/400）</li>
     * </ul>
     */
    @Transactional
    public LoginResponse loginByCasdoor(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("统一身份授权码不能为空");
        }
        if (!casdoorProperties.isEnabled()) {
            throw new IllegalStateException("统一身份认证未启用");
        }

        CasdoorClient.CasdoorUser casdoorUser;
        try {
            casdoorUser = casdoorClient.authorizeAndFetchUser(code);
        } catch (CasdoorApiException e) {
            log.warn("[Casdoor] 换码/取身份失败: {}", e.getMessage());
            throw new AuthenticationException("CASDOOR_AUTH_FAILED", "统一身份认证失败，请重试");
        }

        // 教师准入（清单 D02）：先于绑定查询，非教师不触库
        if (!CasdoorTeacherGate.isTeacher(casdoorUser.groups(), casdoorProperties.getTeacherGroup())) {
            log.info("[Casdoor] 非教师组身份被拒绝: sub={}, groups={}", casdoorUser.sub(), casdoorUser.groups());
            throw new AuthenticationException("CASDOOR_NOT_TEACHER", "统一身份认证登录仅限教职工账号");
        }

        CasdoorUserBinding binding = casdoorUserBindingService.resolveBySub(casdoorUser.sub(), casdoorUser);
        User user = loadActiveCasdoorUser(binding.getSysUserId(), casdoorUser);

        List<String> roleCodes = userRepository.findRoleCodesByUserId(user.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(user.getId());
        String accessToken = jwtTokenService.generateToken(user, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(user, roleCodes);

        log.info("[Casdoor] 统一身份登录成功: sub={}, dw={}, sysUserId={}",
                casdoorUser.sub(), casdoorUser.dw(), user.getId());
        return buildLoginResponse(user, roleCodes, permissions, accessToken, refreshToken);
    }

    /**
     * 钉钉多身份切换：为同一钉钉号下的另一个系统账号签发新令牌，效果等同换账号登录。
     *
     * <p>归属校验以令牌里的当前账号为准，不信请求体：当前账号必须绑在这个钉钉号上，目标账号也必须
     * 绑在这个钉钉号上，缺一都拒绝。请求体的 dingTalkUserId 只做一致性核对，传空则以当前账号的绑定为准。
     *
     * <p>旧令牌不拉黑：新旧令牌并存，旧令牌在到期或登出前照常可用。
     *
     * @param dingTalkUserId   请求体里的钉钉号，可空
     * @param targetSysUserId  要切到的系统账号
     * @param currentSysUserId 令牌里的当前系统账号
     */
    @Transactional(readOnly = true)
    public LoginResponse switchIdentity(String dingTalkUserId, Long targetSysUserId, Long currentSysUserId) {
        if (currentSysUserId == null || targetSysUserId == null) {
            throw identityNotAllowed(currentSysUserId, targetSysUserId, "当前登录身份或目标账号缺失");
        }
        DingTalkUserBinding currentBinding = dingTalkUserBindingService.findBySysUserId(currentSysUserId)
                .orElseThrow(() -> identityNotAllowed(currentSysUserId, targetSysUserId, "当前登录身份未绑定钉钉"));
        if (dingTalkUserId != null && !dingTalkUserId.isBlank()
                && !dingTalkUserId.equals(currentBinding.getDingTalkUserId())) {
            throw identityNotAllowed(currentSysUserId, targetSysUserId, "请求体钉钉号与当前登录身份不一致");
        }

        String ownerDingTalkUserId = currentBinding.getDingTalkUserId();
        List<DingTalkUserBinding> bindings = dingTalkUserBindingService.findAllByDingTalkUserId(ownerDingTalkUserId);
        boolean targetBound = bindings.stream()
                .anyMatch(binding -> targetSysUserId.equals(binding.getSysUserId()));
        if (!targetBound) {
            throw identityNotAllowed(currentSysUserId, targetSysUserId, "目标账号不在该钉钉号的绑定内");
        }

        User target = userRepository.findById(targetSysUserId)
                .filter(User::getIsActive)
                .orElseThrow(() -> identityNotAllowed(currentSysUserId, targetSysUserId,
                        "目标账号已停用", "目标身份已停用，请联系管理员"));

        List<String> roleCodes = userRepository.findRoleCodesByUserId(target.getId());
        List<String> permissions = userRepository.findPermissionCodesByUserId(target.getId());
        String accessToken = jwtTokenService.generateToken(target, roleCodes);
        String refreshToken = jwtTokenService.generateRefreshToken(target, roleCodes);

        Long fromOrgId = userRepository.findById(currentSysUserId).map(User::getOrgId).orElse(null);
        log.info("[Identity] 钉钉身份切换：dingTalkUserId={}, fromUserId={}, fromOrgId={}, toUserId={}, toOrgId={}, at={}",
                ownerDingTalkUserId, currentSysUserId, fromOrgId, target.getId(), target.getOrgId(),
                LocalDateTime.now());

        LoginResponse response = buildLoginResponse(target, roleCodes, permissions, accessToken, refreshToken);
        response.setIdentities(toIdentities(bindings));
        return response;
    }

    /**
     * 用户注册
     */
    @Transactional
    public User register(String username, String password, String realName) {
        UsernamePolicy.validate(username);
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("请输入密码");
        }

        if (userRepository.findByUsername(username).isPresent()) {
            throw new IllegalArgumentException("用户名已存在");
        }

        // 等保批次3a：注册设置密码走完整密码策略（8-20 位 + 四类字符至少三类），登录不校验
        PasswordPolicy.validateLength(password);

        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(password));
        user.setRealName(realName);
        user.setIsActive(true);
        // 等保批次3a：新密码起算有效期，注册即可正常登录（无需强制改密）
        user.setPasswordChangedAt(LocalDateTime.now());
        user.setMustChangePassword(false);

        return userRepository.save(user);
    }

    /**
     * 验证Token
     */
    public boolean validateToken(String token) {
        return jwtTokenService.validateToken(token);
    }

    public void logout(String token) {
        // 等保安全审计：登出落 audit_log。先取 userId 再拉黑（拉黑后仍可解析，但取一次更稳）；
        // 无效令牌取不到 userId 时不记登出，拉黑照常执行。
        Long userId = null;
        try {
            userId = jwtTokenService.getUserIdFromToken(token);
        } catch (Exception ignored) {
            // 令牌无效/过期：照常走拉黑幂等路径，不记登出审计
        }
        jwtTokenService.blacklistToken(token);
        securityAuditRecorder.recordLogout(userId);
    }

    /**
     * 获取当前用户ID
     */
    public Long getUserIdFromToken(String token) {
        return jwtTokenService.getUserIdFromToken(token);
    }

    /**
     * 刷新访问令牌
     */
    public Map<String, Object> refreshToken(String refreshToken) {
        return jwtTokenService.refreshToken(refreshToken);
    }

    /**
     * 获取当前用户权限编码列表
     */
    @Transactional(readOnly = true)
    public List<String> getPermissionCodes(Long userId) {
        if (userId == null || userId <= 0) {
            return List.of();
        }
        return userRepository.findPermissionCodesByUserId(userId);
    }

    /**
     * 有效权限明细：每个权限码来自哪个角色、角色作用域是否对用户组织有效。
     * 供 GET /auth/permissions/effective 核对使用。
     */
    @Transactional(readOnly = true)
    public List<EffectivePermission> getEffectivePermissions(Long userId) {
        if (userId == null || userId <= 0) {
            return List.of();
        }
        List<Object[]> rows = userRepository.findEffectivePermissionRows(userId);
        List<EffectivePermission> result = new java.util.ArrayList<>(rows.size());
        for (Object[] row : rows) {
            Object scopeOrgId = row[3];
            result.add(new EffectivePermission(
                    row[0] == null ? null : row[0].toString(),
                    row[1] == null ? null : row[1].toString(),
                    row[2] == null ? null : row[2].toString(),
                    scopeOrgId == null ? null : ((Number) scopeOrgId).longValue(),
                    Boolean.TRUE.equals(row[4])
            ));
        }
        return result;
    }

    /** 有效权限明细行。 */
    public record EffectivePermission(
            String permCode,
            String roleCode,
            String dataAccessMode,
            Long scopeOrgId,
            Boolean scopeValid
    ) {
    }

    private User loadActiveUser(Long sysUserId) {
        return userRepository.findById(sysUserId)
                .filter(User::getIsActive)
                .orElseThrow(() -> new AuthenticationException(
                        "DINGTALK_UNBOUND", "尚未开通本系统账号，请联系系统管理员开通"));
    }

    /**
     * Casdoor 路径专用的账号加载：账号不存在/停用抛 CASDOOR_UNBOUND（清单 D03 统一口径）。
     * 不复用 {@link #loadActiveUser}——那会带上 DINGTALK_UNBOUND 码，前端按钉钉语义提示。
     */
    private User loadActiveCasdoorUser(Long sysUserId, CasdoorClient.CasdoorUser casdoorUser) {
        return userRepository.findById(sysUserId)
                .filter(User::getIsActive)
                .orElseThrow(() -> {
                    // 清单 U02：停用/缺失账号的留痕，便于管理员对照绑定关系排查
                    log.warn("[Casdoor] 统一身份对应的系统账号不存在或已停用: sub={}, sysUserId={}",
                            casdoorUser.sub(), sysUserId);
                    return new AuthenticationException(
                            "CASDOOR_UNBOUND", CasdoorUserBindingService.UNBOUND_MESSAGE);
                });
    }

    private LoginResponse buildLoginResponse(User user, List<String> roleCodes, List<String> permissions,
                                             String accessToken, String refreshToken) {
        var organization = organizationRepository.findById(user.getOrgId()).orElse(null);
        return LoginResponse.fromUser(
                user,
                roleCodes,
                organization != null ? organization.getName() : null,
                organization != null ? organization.getType().name() : null,
                permissions,
                accessToken,
                refreshToken,
                jwtTokenService.getExpirationSeconds()
        );
    }

    /**
     * 账号密码登录的账号若绑定了钉钉号，同样带出全部身份；没绑定的保持空列表，
     * 前端只在 identities 多于一条时显示切换入口。
     */
    private void fillIdentitiesIfBound(Long sysUserId, LoginResponse response) {
        DingTalkUserBinding binding = dingTalkUserBindingService.findBySysUserId(sysUserId).orElse(null);
        if (binding == null) {
            return;
        }
        response.setIdentities(toIdentities(
                dingTalkUserBindingService.findAllByDingTalkUserId(binding.getDingTalkUserId())));
    }

    /**
     * 绑定列表 → 身份列表。入参已按 sys_user_id 升序，席位号即列表位次（从 1 起）。
     * 账号按 sysUserId 批量查出（含姓名，前端身份菜单要用各身份自己的姓名）；
     * 账号已被删除的极端情况仍保留席位条目、姓名等字段置空（防御，正常不会发生）。
     * 已停用账号照常列出，切过去时由 {@link #switchIdentity} 拦截。
     */
    private List<LoginResponse.IdentityDTO> toIdentities(List<DingTalkUserBinding> bindings) {
        if (bindings.isEmpty()) {
            return List.of();
        }
        List<Long> sysUserIds = bindings.stream().map(DingTalkUserBinding::getSysUserId).toList();
        Map<Long, User> users = new HashMap<>();
        for (User user : userRepository.findAllByIds(sysUserIds)) {
            users.put(user.getId(), user);
        }

        List<LoginResponse.IdentityDTO> identities = new ArrayList<>(bindings.size());
        for (DingTalkUserBinding binding : bindings) {
            User identity = users.get(binding.getSysUserId());
            SysOrg organization = identity == null || identity.getOrgId() == null
                    ? null
                    : organizationRepository.findById(identity.getOrgId()).orElse(null);
            identities.add(new LoginResponse.IdentityDTO(
                    binding.getSysUserId(),
                    identity != null ? identity.getOrgId() : null,
                    organization != null ? organization.getName() : null,
                    organization != null ? organization.getType().name() : null,
                    identity != null ? userRepository.findRoleCodesByUserId(identity.getId()) : List.of(),
                    identities.size() + 1,
                    identity != null ? identity.getRealName() : null
            ));
        }
        return List.copyOf(identities);
    }

    /** 归属校验不过：记一条 warn 便于追查，再抛 IDENTITY_NOT_ALLOWED（HTTP 403，映射在 GlobalExceptionHandler）。 */
    private AuthenticationException identityNotAllowed(Long fromUserId, Long toUserId, String reason) {
        return identityNotAllowed(fromUserId, toUserId, reason, "身份不属于当前钉钉账号");
    }

    private AuthenticationException identityNotAllowed(Long fromUserId, Long toUserId, String reason, String message) {
        log.warn("[Identity] 钉钉身份切换被拒绝：fromUserId={}, toUserId={}, reason={}",
                fromUserId, toUserId, reason);
        return new AuthenticationException(IDENTITY_NOT_ALLOWED, message);
    }

    private java.util.Optional<User> findUserByAccount(String account) {
        if (ContactInfoPolicy.looksLikeEmail(account)) {
            return userRepository.findByEmail(account);
        }
        if (ContactInfoPolicy.looksLikePhone(account)) {
            return userRepository.findByPhone(account);
        }
        return userRepository.findByUsername(account);
    }
}
