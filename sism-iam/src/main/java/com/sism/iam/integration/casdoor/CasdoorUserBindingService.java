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

    /**
     * Casdoor 路径「无绑定 / 本地账号不存在 / 本地账号停用」三种情况的统一文案
     * （清单 D03：对外只说账号未开通或已停用，不区分内部原因）。
     */
    public static final String UNBOUND_MESSAGE = "统一身份认证账号未开通或已停用，请联系管理员";

    private final CasdoorUserBindingRepository bindingRepository;

    /**
     * 按统一身份 sub 解析绑定。sub 来自 Casdoor userinfo（跨系统唯一），可信。
     *
     * <p>异常语义（清单 D03）：未绑定 → CASDOOR_UNBOUND（HTTP 400，与钉钉未绑定口径一致）。
     *
     * @param sub        学校唯一标识（userinfo.sub）
     * @param casdoorUser 本次登录的完整校内身份，仅用于未绑定时的管理员核对留痕（清单 U02），
     *                    不参与绑定判定；不能为 null
     */
    @Transactional(readOnly = true)
    public CasdoorUserBinding resolveBySub(String sub, CasdoorClient.CasdoorUser casdoorUser) {
        return bindingRepository.findByCasdoorSub(sub)
                .orElseThrow(() -> {
                    // 清单 U02：教师组身份未预绑的留痕——供管理员核对工号/单位后人工预绑。
                    // 只记核对用明文字段，不含授权码、令牌与密钥。
                    log.info("[Casdoor] 教师身份未预绑定系统账号: sub={}, name={}, gh={}, dw={}",
                            sub, casdoorUser.name(), casdoorUser.gh(), casdoorUser.dw());
                    return new AuthenticationException("CASDOOR_UNBOUND", UNBOUND_MESSAGE);
                });
    }
}
