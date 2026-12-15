package com.sism.iam.integration.casdoor;

import com.sism.iam.integration.casdoor.domain.CasdoorUserBinding;
import com.sism.iam.integration.casdoor.domain.CasdoorUserBindingRepository;
import com.sism.shared.domain.exception.AuthenticationException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Casdoor 统一身份绑定解析：手动一对一映射（2026-12-15 拍板）。
 *
 * <p>绑定行由管理员按学校提供的用户名单预先维护（本期无管理接口，直接入库）；
 * 登录侧只做「sub → 绑定行」查询，未绑定/账号停用一律拒绝，绝不自动建号。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class CasdoorUserBindingService {

    private final CasdoorUserBindingRepository bindingRepository;

    /**
     * 按统一身份 sub 解析绑定。sub 来自 Casdoor userinfo（跨系统唯一），可信。
     *
     * <p>异常语义（与钉钉登录对齐）：
     * <ul>
     *   <li>未绑定 → CASDOOR_UNBOUND（401）</li>
     * </ul>
     */
    @Transactional(readOnly = true)
    public CasdoorUserBinding resolveBySub(String sub) {
        return bindingRepository.findByCasdoorSub(sub)
                .orElseThrow(() -> {
                    log.info("[Casdoor] 统一身份未绑定系统账号: sub={}", sub);
                    return new AuthenticationException(
                            "CASDOOR_UNBOUND", "该统一身份账号未绑定系统账号，请联系管理员");
                });
    }
}
