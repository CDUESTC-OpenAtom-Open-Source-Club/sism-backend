package com.sism.iam.integration.casdoor.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface CasdoorUserBindingRepository extends JpaRepository<CasdoorUserBinding, Long> {

    /** 按统一身份 sub 取绑定（登录主路径）。 */
    Optional<CasdoorUserBinding> findByCasdoorSub(String casdoorSub);

    /** 按系统账号取绑定（反向核对用）。 */
    Optional<CasdoorUserBinding> findBySysUserId(Long sysUserId);
}
