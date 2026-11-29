package com.sism.iam.integration.dingtalk.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DingTalkUserBindingRepository extends JpaRepository<DingTalkUserBinding, Long> {

    Optional<DingTalkUserBinding> findBySysUserId(Long sysUserId);

    /**
     * 按钉钉号取单条绑定。V108 起一个钉钉号可绑多个系统账号，命中多条时 Spring Data 会抛
     * IncorrectResultSizeDataAccessException，只适合确认单绑定的旧链路；需要全部身份用
     * {@link #findAllByDingTalkUserId}。
     */
    Optional<DingTalkUserBinding> findByDingTalkUserId(String dingTalkUserId);

    /**
     * 按钉钉号取全部绑定（参数绑定派生查询，返回顺序不保证，排序由调用方处理）。
     */
    List<DingTalkUserBinding> findAllByDingTalkUserId(String dingTalkUserId);

    Optional<DingTalkUserBinding> findByDingTalkUnionId(String dingTalkUnionId);

    /**
     * 按 unionId 取全部绑定（扫码登录的兜底查询：userid 换算不出来时按 unionId 找）。
     * 返回顺序不保证，排序由调用方处理。
     */
    List<DingTalkUserBinding> findAllByDingTalkUnionId(String dingTalkUnionId);
}
