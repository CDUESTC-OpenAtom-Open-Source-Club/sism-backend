package com.sism.iam.integration.casdoor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 学校 Casdoor（cas.cduestc.cn）OAuth2 客户端，端点契约以学校对接手册
 * 与 OIDC 发现端点（/.well-known/openid-configuration，2026-12-15 实测）为准：
 *
 * <ul>
 *   <li>授权端点  GET  {host}/login/oauth/authorize（前端重定向，本类只拼 URL）</li>
 *   <li>令牌端点  POST {host}/api/login/oauth/access_token（client_secret_post）</li>
 *   <li>用户信息  GET  {host}/api/userinfo（Bearer access_token）</li>
 * </ul>
 *
 * <p>令牌端点认证方式支持 client_secret_post/basic（发现端点实测），按手册主推
 * 用 JSON 请求体（client_secret_post）。授权码一次性、短时效（expires_in 7200），
 * 本客户端只做「code → userinfo」单程换取，不持有/刷新长期令牌（登录态是 SISM 自有 JWT）。
 */
@Component
@Slf4j
public class CasdoorClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final CasdoorProperties properties;
    private final HttpClient httpClient;
    /** 出站守卫（清单 C06）：每次发送前校验目标 URL，只放行配置学校的公网 https/http 地址。 */
    private final CasdoorEndpointGuard endpointGuard;

    /**
     * userinfo 返回的校内身份。sub 是跨系统唯一标识（映射主键）；
     * gh/xh/dw 为工号/学号/校内单位（手册定义，具体语义以学校侧确认为准）。
     */
    public record CasdoorUser(
            String sub,
            String username,
            String name,
            String preferredUsername,
            String email,
            String gh,
            String xh,
            String dw,
            List<String> groups,
            List<String> roles
    ) {}

    /** 令牌端点响应中本系统关心的字段（refresh_token 本期不留存）。 */
    public record CasdoorToken(String accessToken, String tokenType, int expiresInSeconds) {}

    // 多构造器时须显式标注主构造器，测试构造器仅供直接 new；否则 Spring 会找无参构造并在启动时报 NoSuchMethodException。
    @Autowired
    public CasdoorClient(CasdoorProperties properties) {
        this(properties,
                new CasdoorEndpointGuard(properties),
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                        // 清单 C06：不跟随任何重定向，杜绝绕过出站校验的后续跳
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    // 多构造器时须显式标注主构造器，测试构造器仅供直接 new；生产装配只走上面的 @Autowired 构造器。
    /** 单测构造：本地 mock server（127.0.0.1）注入放行的守卫替身，生产代码不走这条路。 */
    CasdoorClient(CasdoorProperties properties, CasdoorEndpointGuard endpointGuard, HttpClient httpClient) {
        this.properties = properties;
        this.endpointGuard = endpointGuard;
        this.httpClient = httpClient;
    }

    public boolean isAvailable() {
        return properties.isConfigured();
    }

    /**
     * 拼授权端点 URL（浏览器重定向用）。state 由前端生成并在回调时校验（防 CSRF），
     * 本端点不持久化。URL 编码按 RFC 3986 表单编码，scope 空格编码为 %20。
     */
    public String buildAuthorizeUrl(String state) {
        if (!isAvailable()) {
            throw new CasdoorApiException("Casdoor 集成未启用或凭证未配置");
        }
        return properties.getHost() + "/login/oauth/authorize"
                + "?client_id=" + urlencode(properties.getClientId())
                + "&redirect_uri=" + urlencode(properties.getRedirectUri())
                + "&response_type=code"
                + "&scope=" + urlencode(properties.getScope())
                + "&state=" + urlencode(state == null ? "" : state);
    }

    /** 授权码换 access_token（POST JSON，client_secret_post）。 */
    public CasdoorToken exchangeToken(String code) {
        if (!isAvailable()) {
            throw new CasdoorApiException("Casdoor 集成未启用或凭证未配置");
        }
        String url = properties.getHost() + "/api/login/oauth/access_token";
        String body;
        try {
            body = MAPPER.writeValueAsString(Map.of(
                    "grant_type", "authorization_code",
                    "client_id", properties.getClientId(),
                    "client_secret", properties.getClientSecret(),
                    "code", code));
        } catch (IOException e) {
            throw new CasdoorApiException("Casdoor 换码请求序列化失败", e);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        JsonNode json = readJson(request);
        // Casdoor 失败时返回 {"error": "..."} 或 {"status":"error",...}，成功必有 access_token
        if (!json.hasNonNull("access_token")) {
            String error = json.path("error").asText(json.path("status").asText("unknown"));
            throw new CasdoorApiException("Casdoor 换码被拒: " + error);
        }
        return new CasdoorToken(
                json.get("access_token").asText(),
                json.path("token_type").asText("Bearer"),
                json.path("expires_in").asInt(0));
    }

    /** 取当前登录用户信息（Bearer access_token）。 */
    public CasdoorUser fetchUserinfo(String accessToken) {
        String url = properties.getHost() + "/api/userinfo";
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + accessToken)
                .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                .GET()
                .build();
        JsonNode json = readJson(request);
        // userinfo 失败形态：{"status":"error","msg":...}（2026-12-15 无 token 实测）
        if (!json.hasNonNull("sub") && "error".equals(json.path("status").asText(""))) {
            throw new CasdoorApiException("Casdoor userinfo 拒绝: " + json.path("msg").asText("unknown"));
        }
        String sub = requiredText(json, "sub");
        return new CasdoorUser(
                sub,
                json.path("username").asText(""),
                json.path("name").asText(""),
                json.path("preferred_username").asText(""),
                json.path("email").asText(""),
                json.path("gh").asText(""),
                json.path("xh").asText(""),
                json.path("dw").asText(""),
                readStringList(json, "groups"),
                readStringList(json, "roles"));
    }

    /** 换码 + 取 userinfo 一步到位（登录编排用，任一步失败都归一为 CasdoorApiException）。 */
    public CasdoorUser authorizeAndFetchUser(String code) {
        CasdoorToken token = exchangeToken(code);
        return fetchUserinfo(token.accessToken());
    }

    private JsonNode readJson(HttpRequest request) {
        // 清单 C06：所有出站请求的统一闸口，校验目标 URL（协议/主机/解析地址）后才发送
        endpointGuard.check(request.uri().toString());
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new CasdoorApiException("Casdoor 服务不可达", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CasdoorApiException("Casdoor 调用被中断", e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new CasdoorApiException("Casdoor HTTP " + response.statusCode());
        }
        try {
            return MAPPER.readTree(response.body());
        } catch (IOException e) {
            throw new CasdoorApiException("Casdoor 响应解析失败", e);
        }
    }

    private static String requiredText(JsonNode json, String field) {
        String value = json.path(field).asText("");
        if (value.isBlank()) {
            throw new CasdoorApiException("Casdoor userinfo 缺少字段: " + field);
        }
        return value;
    }

    private static List<String> readStringList(JsonNode json, String field) {
        JsonNode array = json.path(field);
        List<String> values = new ArrayList<>();
        if (array.isArray()) {
            array.forEach(item -> values.add(item.asText("")));
        }
        return values;
    }

    private static String urlencode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
