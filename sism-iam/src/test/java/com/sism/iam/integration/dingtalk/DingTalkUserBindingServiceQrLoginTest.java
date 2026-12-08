package com.sism.iam.integration.dingtalk;

import com.sism.iam.domain.user.UserRepository;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBinding;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBindingRepository;
import com.sism.shared.domain.exception.AuthenticationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 扫码登录换码链路：QR 授权码 → unionId → userid → 绑定列表。
 * 只覆盖换码与绑定解析的异常分支与成功路径，自动绑定逻辑不在扫码链路内（见 resolveAllByQrAuthCode 注释）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DingTalkUserBindingService 扫码登录换码")
class DingTalkUserBindingServiceQrLoginTest {

    private static final String QR_AUTH_CODE = "qr-auth-code-1";
    private static final String UNION_ID = "union_zhangming";
    private static final String DINGTALK_USER = "dt_zhangming";

    @Mock
    private DingTalkClient dingTalkClient;

    @Mock
    private DingTalkUserBindingRepository bindingRepository;

    @Mock
    private UserRepository userRepository;

    private DingTalkUserBindingService service;

    @BeforeEach
    void setUp() {
        service = new DingTalkUserBindingService(dingTalkClient, bindingRepository, userRepository);
    }

    @Test
    @DisplayName("成功：unionId 换 userid 后带出全部绑定，按 sys_user_id 升序，不触发自动绑定")
    void resolveAllByQrAuthCodeShouldReturnEveryBindingOrderedBySysUserId() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(UNION_ID, "openid_1", "张明"));
        when(dingTalkClient.getUserIdByUnionId(UNION_ID)).thenReturn(DINGTALK_USER);
        when(bindingRepository.findAllByDingTalkUserId(DINGTALK_USER))
                .thenReturn(List.of(binding(100L, DINGTALK_USER), binding(44L, DINGTALK_USER)));

        List<DingTalkUserBinding> bindings = service.resolveAllByQrAuthCode(QR_AUTH_CODE);

        assertEquals(2, bindings.size());
        assertEquals(44L, bindings.get(0).getSysUserId());
        assertEquals(100L, bindings.get(1).getSysUserId());
        verify(dingTalkClient, never()).getUserDetailByUserId(anyString());
    }

    @Test
    @DisplayName("userid 换不出来：回退按 unionId 查绑定")
    void resolveAllByQrAuthCodeShouldFallBackToUnionIdWhenUserIdMissing() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(UNION_ID, null, null));
        when(dingTalkClient.getUserIdByUnionId(UNION_ID)).thenReturn(null);
        when(bindingRepository.findAllByDingTalkUnionId(UNION_ID))
                .thenReturn(List.of(binding(100L, DINGTALK_USER), binding(44L, DINGTALK_USER)));

        List<DingTalkUserBinding> bindings = service.resolveAllByQrAuthCode(QR_AUTH_CODE);

        assertEquals(2, bindings.size());
        assertEquals(44L, bindings.get(0).getSysUserId());
        assertEquals(100L, bindings.get(1).getSysUserId());
    }

    @Test
    @DisplayName("集成未启用：直接拒绝，不打钉钉接口")
    void resolveAllByQrAuthCodeShouldRejectWhenIntegrationDisabled() {
        when(dingTalkClient.isAvailable()).thenReturn(false);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("钉钉集成未启用", exception.getMessage());
        verify(dingTalkClient, never()).getSnsUserByQrCode(anyString());
    }

    @Test
    @DisplayName("授权码为空：参数错误")
    void resolveAllByQrAuthCodeShouldRejectBlankAuthCode() {
        assertThrows(IllegalArgumentException.class, () -> service.resolveAllByQrAuthCode(" "));
        assertThrows(IllegalArgumentException.class, () -> service.resolveAllByQrAuthCode(null));
    }

    @Test
    @DisplayName("钉钉换码失败（授权码无效/接口不可用）：DINGTALK_QR_AUTH_FAILED")
    void resolveAllByQrAuthCodeShouldMapDingTalkFailureToQrAuthFailed() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenThrow(new DingTalkApiException("errcode=40089"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_QR_AUTH_FAILED", exception.getCode());
        assertEquals("扫码登录失败，请刷新二维码重试", exception.getMessage());
        verify(dingTalkClient, never()).getUserIdByUnionId(anyString());
    }

    @Test
    @DisplayName("钉钉响应缺 unionId：DINGTALK_QR_AUTH_FAILED")
    void resolveAllByQrAuthCodeShouldRejectWhenUnionIdMissing() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(null, "openid_1", "张明"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_QR_AUTH_FAILED", exception.getCode());
    }

    @Test
    @DisplayName("unionId 换 userid 接口失败（如企业外钉钉号 60121）：DINGTALK_UNBOUND")
    void resolveAllByQrAuthCodeShouldMapUnionIdLookupFailureToUnbound() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(UNION_ID, null, null));
        when(dingTalkClient.getUserIdByUnionId(UNION_ID))
                .thenThrow(new DingTalkApiException("errcode=60121"));

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        assertEquals("尚未开通本系统账号，请联系系统管理员开通", exception.getMessage());
    }

    @Test
    @DisplayName("unionId 换 userid 返回空且无 unionId 历史绑定：DINGTALK_UNBOUND")
    void resolveAllByQrAuthCodeShouldRejectWhenUserIdMissingAndNoUnionIdBinding() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(UNION_ID, null, null));
        when(dingTalkClient.getUserIdByUnionId(UNION_ID)).thenReturn(null);
        when(bindingRepository.findAllByDingTalkUnionId(UNION_ID)).thenReturn(List.of());

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        assertEquals("尚未开通本系统账号，请联系系统管理员开通", exception.getMessage());
    }

    @Test
    @DisplayName("换码成功但没有任何绑定：DINGTALK_UNBOUND，不落绑定")
    void resolveAllByQrAuthCodeShouldRejectUnboundDingTalkUser() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getSnsUserByQrCode(QR_AUTH_CODE))
                .thenReturn(new DingTalkClient.DingTalkSnsUser(UNION_ID, null, null));
        when(dingTalkClient.getUserIdByUnionId(UNION_ID)).thenReturn(DINGTALK_USER);
        when(bindingRepository.findAllByDingTalkUserId(DINGTALK_USER)).thenReturn(List.of());
        when(bindingRepository.findAllByDingTalkUnionId(UNION_ID)).thenReturn(List.of());

        AuthenticationException exception = assertThrows(
                AuthenticationException.class,
                () -> service.resolveAllByQrAuthCode(QR_AUTH_CODE)
        );

        assertEquals("DINGTALK_UNBOUND", exception.getCode());
        assertEquals("尚未开通本系统账号，请联系系统管理员开通", exception.getMessage());
        verify(dingTalkClient, never()).getUserDetailByUserId(anyString());
    }

    private DingTalkUserBinding binding(Long sysUserId, String dingTalkUserId) {
        DingTalkUserBinding binding = new DingTalkUserBinding();
        binding.setSysUserId(sysUserId);
        binding.setDingTalkUserId(dingTalkUserId);
        binding.setDingTalkUnionId(UNION_ID);
        return binding;
    }
}
