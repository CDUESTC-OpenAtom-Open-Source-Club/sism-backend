package com.sism.iam.integration.dingtalk.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V108 多身份回归：一个钉钉号可绑多个系统账号，findAllByDingTalkUserId 要一次取全；
 * 同一对 (钉钉号, 系统账号) 与同一个系统账号仍不可重复。
 * 建表见 test/resources/schema.sql（与 V86 + V108 生产态对齐）。
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = com.sism.iam.TestApplication.class)
@DisplayName("钉钉绑定仓库多身份回归（V108）")
class DingTalkUserBindingRepositoryTest {

    private static final String DINGTALK_USER = "dt_zhangming";

    @Autowired
    private DingTalkUserBindingRepository repository;

    @Test
    @DisplayName("同一钉钉号的两条绑定都能存下，并能一次全部取出")
    void shouldPersistAndReturnEveryBindingOfOneDingTalkUser() {
        repository.save(binding(44L, DINGTALK_USER));
        repository.save(binding(100L, DINGTALK_USER));
        repository.save(binding(7L, "dt_other"));
        repository.flush();

        List<DingTalkUserBinding> bindings = repository.findAllByDingTalkUserId(DINGTALK_USER);

        assertThat(bindings)
                .extracting(DingTalkUserBinding::getSysUserId)
                .containsExactlyInAnyOrder(44L, 100L);
        assertThat(repository.findAllByDingTalkUserId("dt_other"))
                .extracting(DingTalkUserBinding::getSysUserId)
                .containsExactly(7L);
        assertThat(repository.findAllByDingTalkUserId("dt_nobody")).isEmpty();
    }

    @Test
    @DisplayName("同一对 (钉钉号, 系统账号) 仍不可重复")
    void shouldStillRejectDuplicatePair() {
        repository.save(binding(44L, DINGTALK_USER));
        repository.flush();

        assertThatThrownBy(() -> repository.saveAndFlush(binding(44L, DINGTALK_USER)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("同一个系统账号仍只能绑一个钉钉号")
    void shouldStillRejectOneSysUserBoundTwice() {
        repository.save(binding(44L, DINGTALK_USER));
        repository.flush();

        assertThatThrownBy(() -> repository.saveAndFlush(binding(44L, "dt_other")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static DingTalkUserBinding binding(Long sysUserId, String dingTalkUserId) {
        DingTalkUserBinding binding = new DingTalkUserBinding();
        binding.setSysUserId(sysUserId);
        binding.setDingTalkUserId(dingTalkUserId);
        return binding;
    }
}
