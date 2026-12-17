package com.sism.iam.integration.casdoor;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 学校统一身份认证（Casdoor，cas.cduestc.cn）对接配置。
 *
 * <p>与钉钉接入同构：enabled 总开关默认关闭，未启用时所有端点降级为
 * 「未配置」响应，本地开发与既有测试不依赖学校侧连通性。
 *
 * <p>安全边界：clientSecret 是后端机密，只允许经环境变量注入服务器 .env，
 * 禁止下发前端、禁止写入仓库或日志。
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.casdoor")
public class CasdoorProperties {

    /** 总开关：关闭时 /auth/casdoor/* 一律返回未启用，前端不显示统一身份认证入口。 */
    private boolean enabled = false;

    /** 应用唯一标识（OAuth2 client_id，公开信息）。 */
    private String clientId = "";

    /** 应用密钥（OAuth2 client_secret，机密，仅后端持有）。 */
    private String clientSecret = "";

    /**
     * 授权回调地址，必须与 Casdoor 应用配置里登记的完全一致
     * （协议/域名/端口/路径精确匹配）。测试期为校内 IP，正式为备案域名。
     */
    private String redirectUri = "";

    /** 学校 Casdoor 服务基础地址。 */
    private String host = "https://cas.cduestc.cn";

    /** 授权 scope，多个用空格分隔；userinfo 返回字段随 scope 变化。 */
    private String scope = "openid profile email";

    /**
     * 教师组全名（清单 D02）：userinfo.groups 的元素必须与之完整精确相等
     * （不剥空白、不忽略大小写）才允许登录；双组并存按教师，仅学生/空/未知组一律拒绝。
     */
    private String teacherGroup = "cduestc/cduestc_teacher";

    private int timeoutSeconds = 15;

    /** 登录是否可用：总开关 + 三项凭证齐备。 */
    public boolean isConfigured() {
        return enabled
                && clientId != null && !clientId.isBlank()
                && clientSecret != null && !clientSecret.isBlank()
                && redirectUri != null && !redirectUri.isBlank();
    }
}
