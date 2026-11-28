package com.sism.iam.integration.dingtalk;

import com.sism.iam.domain.user.User;
import com.sism.iam.domain.user.UserRepository;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBinding;
import com.sism.iam.integration.dingtalk.domain.DingTalkUserBindingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V108 多身份：一个钉钉号可绑多个系统账号。resolveAllByAuthCode 要带出全部绑定，
 * 兼容旧链路的 resolveByAuthCode 在多绑定下不能再抛「结果不唯一」。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("DingTalkUserBindingService 多绑定解析")
class DingTalkUserBindingServiceTest {

    private static final String AUTH_CODE = "auth-code-1";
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
    @DisplayName("已有两条绑定：全部返回，按 sys_user_id 升序，不走自动绑定")
    void resolveAllByAuthCodeShouldReturnEveryBindingOrderedBySysUserId() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getUserIdByAuthCode(AUTH_CODE)).thenReturn(DINGTALK_USER);
        when(bindingRepository.findAllByDingTalkUserId(DINGTALK_USER))
                .thenReturn(List.of(binding(100L, DINGTALK_USER), binding(44L, DINGTALK_USER)));

        List<DingTalkUserBinding> bindings = service.resolveAllByAuthCode(AUTH_CODE);

        assertEquals(2, bindings.size());
        assertEquals(44L, bindings.get(0).getSysUserId());
        assertEquals(100L, bindings.get(1).getSysUserId());
        verify(bindingRepository, never()).findByDingTalkUserId(anyString());
        verify(dingTalkClient, never()).getUserDetailByUserId(anyString());
    }

    @Test
    @DisplayName("兼容旧链路：resolveByAuthCode 多绑定时返回一号身份（sys_user_id 最小）")
    void resolveByAuthCodeShouldReturnPrimaryBindingWhenSeveralExist() {
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getUserIdByAuthCode(AUTH_CODE)).thenReturn(DINGTALK_USER);
        when(bindingRepository.findAllByDingTalkUserId(DINGTALK_USER))
                .thenReturn(List.of(binding(100L, DINGTALK_USER), binding(44L, DINGTALK_USER)));

        DingTalkUserBinding primary = service.resolveByAuthCode(AUTH_CODE);

        assertEquals(44L, primary.getSysUserId());
        verify(bindingRepository, never()).findByDingTalkUserId(anyString());
    }

    @Test
    @DisplayName("一条绑定都没有：按手机号自动绑定主身份，只返回一条")
    void resolveAllByAuthCodeShouldAutoBindPrimaryWhenNoBindingExists() {
        User user = new User();
        user.setId(44L);
        user.setUsername("zlb_reporter");
        user.setIsActive(true);
        when(dingTalkClient.isAvailable()).thenReturn(true);
        when(dingTalkClient.getUserIdByAuthCode(AUTH_CODE)).thenReturn(DINGTALK_USER);
        when(bindingRepository.findAllByDingTalkUserId(DINGTALK_USER)).thenReturn(List.of());
        when(dingTalkClient.getUserDetailByUserId(DINGTALK_USER))
                .thenReturn(new DingTalkClient.DingTalkUserDetail(DINGTALK_USER, "union-1", "张明", "13800000000"));
        when(userRepository.findByPhone("13800000000")).thenReturn(Optional.of(user));
        when(bindingRepository.findBySysUserId(44L)).thenReturn(Optional.empty());
        when(bindingRepository.save(any(DingTalkUserBinding.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        List<DingTalkUserBinding> bindings = service.resolveAllByAuthCode(AUTH_CODE);

        assertEquals(1, bindings.size());
        assertEquals(44L, bindings.get(0).getSysUserId());
        assertEquals(DINGTALK_USER, bindings.get(0).getDingTalkUserId());
    }

    @Test
    @DisplayName("免登码为空、钉钉集成未启用：按原有语义拒绝")
    void resolveAllByAuthCodeShouldKeepOriginalGuards() {
        IllegalArgumentException blank = assertThrows(
                IllegalArgumentException.class, () -> service.resolveAllByAuthCode(" "));
        when(dingTalkClient.isAvailable()).thenReturn(false);
        IllegalStateException disabled = assertThrows(
                IllegalStateException.class, () -> service.resolveAllByAuthCode(AUTH_CODE));

        assertEquals("authCode is required", blank.getMessage());
        assertEquals("钉钉集成未启用", disabled.getMessage());
        verify(bindingRepository, never()).findAllByDingTalkUserId(anyString());
    }

    @Test
    @DisplayName("按钉钉号查全部绑定：空钉钉号返回空列表且不查库")
    void findAllByDingTalkUserIdShouldReturnEmptyForBlankId() {
        assertTrue(service.findAllByDingTalkUserId(null).isEmpty());
        assertTrue(service.findAllByDingTalkUserId("  ").isEmpty());

        verify(bindingRepository, never()).findAllByDingTalkUserId(anyString());
    }

    private static DingTalkUserBinding binding(Long sysUserId, String dingTalkUserId) {
        DingTalkUserBinding binding = new DingTalkUserBinding();
        binding.setSysUserId(sysUserId);
        binding.setDingTalkUserId(dingTalkUserId);
        return binding;
    }
}
