package com.sism.iam.integration.casdoor.domain;

import com.sism.iam.infrastructure.IamModuleConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v1.5.2 真机启动崩溃（e7b4cdf 修复的 JPA 扫描缺项）同类回归闸：
 * Casdoor 绑定实体/仓储必须能在真实 Spring Data 装配下注入并执行——
 * 显式把 {@link IamModuleConfig} 挂进切片上下文，其 EntityScan/EnableJpaRepositories
 * 声明一旦漏掉 casdoor.domain，本测试会当场炸出来，而不是等到真机启动。
 * 建表见 test/resources/schema.sql（与 V112__casdoor_binding.sql 生产态对齐）。
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = {com.sism.iam.TestApplication.class, IamModuleConfig.class})
@DisplayName("Casdoor 绑定仓储装配与 V112 双向唯一回归")
class CasdoorUserBindingRepositoryTest {

    private static final String SUB = "fa7128abdb5600000000cb12e966db97";

    @Autowired
    private CasdoorUserBindingRepository repository;

    @Test
    @DisplayName("真实 Spring Data 仓储可注入，findByCasdoorSub 能执行并取回绑定")
    void shouldResolveBindingByCasdoorSub() {
        repository.save(binding(44L, SUB));
        repository.save(binding(100L, "sub-student-2"));
        repository.flush();

        Optional<CasdoorUserBinding> found = repository.findByCasdoorSub(SUB);

        assertThat(found).isPresent();
        assertThat(found.get().getSysUserId()).isEqualTo(44L);
        assertThat(repository.findByCasdoorSub("sub-nobody")).isEmpty();
        assertThat(repository.findBySysUserId(100L)).map(CasdoorUserBinding::getCasdoorSub)
                .contains("sub-student-2");
    }

    @Test
    @DisplayName("V112 双向唯一：同一 casdoor_sub 二次插入（绑到不同账号）必须失败")
    void shouldRejectDuplicateSub() {
        repository.saveAndFlush(binding(44L, SUB));

        assertThatThrownBy(() -> repository.saveAndFlush(binding(100L, SUB)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("V112 双向唯一：同一 sys_user_id 二次插入（换 sub）必须失败")
    void shouldRejectDuplicateSysUserId() {
        repository.saveAndFlush(binding(44L, SUB));

        assertThatThrownBy(() -> repository.saveAndFlush(binding(44L, "sub-other")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static CasdoorUserBinding binding(Long sysUserId, String casdoorSub) {
        CasdoorUserBinding binding = new CasdoorUserBinding();
        binding.setSysUserId(sysUserId);
        binding.setCasdoorSub(casdoorSub);
        return binding;
    }
}
