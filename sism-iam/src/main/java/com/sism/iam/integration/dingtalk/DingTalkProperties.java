package com.sism.iam.integration.dingtalk;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.dingtalk")
public class DingTalkProperties {

    /**
     * Master switch; when false every DingTalk call degrades to a no-op so local
     * development and tests never depend on external connectivity.
     */
    private boolean enabled = false;

    private String appKey = "";

    private String appSecret = "";

    /**
     * Public base URL of the H5 microapp, used to build todo detail deep links,
     * e.g. https://sism.blackevil.cn
     */
    private String h5BaseUrl = "";

    /**
     * 企业 corpId，前端 H5 免登 JSAPI 需要它来申请免登码。
     */
    private String corpId = "";

    /**
     * 待办卡片类型 ID（configs/types 接口返回的 id）。配置后待办以自定义
     * 双按钮卡片渲染：原生「完成待办」+ 自定义「查看详情」跳转按钮。
     */
    private String todoCardTypeKey = "";

    /**
     * 企业内部应用 AgentId（h5_app_open AppLink 的 appId 参数）。
     * 未配置时回落到 AppKey（部分场景两者一致，不一致时控制台基础信息页可查）。
     */
    private String agentId = "";

    /**
     * 扫码登录回调地址（原型阶段只用于前端拼授权 URL，后端不校验）。
     *
     * <p>必须与钉钉开放平台「应用能力 → 登录与分享 → 回调域名」里登记的地址完全一致，
     * 协议、域名、端口、路径都要对上，否则钉钉会拒绝回调。默认值只是占位，
     * 真实上线前必须改成生产域名（sism.blackevil.cn），**待钉钉后台确认后校准**。
     */
    private String qrRedirectUri = "http://localhost:3500/login";

    private String oapiBaseUrl = "https://oapi.dingtalk.com";

    private String apiBaseUrl = "https://api.dingtalk.com";

    private int timeoutSeconds = 15;

    public boolean isConfigured() {
        return enabled
                && appKey != null && !appKey.isBlank()
                && appSecret != null && !appSecret.isBlank();
    }

    /**
     * 扫码登录是否可用：除基础凭证外还要有 corpId（前端拼授权 URL 用）。
     * 回调地址留空不影响判定，前端会用当前页面地址兜底。
     */
    public boolean isQrLoginConfigured() {
        return isConfigured() && corpId != null && !corpId.isBlank();
    }

    /** 扫码登录回调地址，未配置时返回空串（前端自行兜底）。 */
    public String resolveQrRedirectUri() {
        return qrRedirectUri == null ? "" : qrRedirectUri.trim();
    }

    /**
     * AppLink appId 缺省回落到 AppKey。
     */
    public String resolveAppLinkAppId() {
        if (agentId != null && !agentId.isBlank()) {
            return agentId;
        }
        return appKey;
    }
}
