package com.sism.iam.integration.dingtalk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin DingTalk Open API client. Endpoint contracts verified against the live API
 * (2026-08): todo executorIds require unionId (not userid); executor status update
 * body is {"executorStatusList":[{"id":unionId,"isDone":true}]}.
 */
@Component
@Slf4j
public class DingTalkClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TOKEN_REFRESH_MARGIN_SECONDS = 300;

    private final DingTalkProperties properties;
    private final HttpClient httpClient;
    private volatile TokenState tokenState;

    private record TokenState(String accessToken, long expiresAtEpochMs) {}

    public record DingTalkUserDetail(
            String userid,
            String unionId,
            String name,
            String mobile
    ) {}

    /**
     * 扫码登录换回的用户身份。unionId 在同一企业内跨应用稳定，openId 只在当前应用内有效，
     * 所以判断"是不是同一个钉钉人"一律用 unionId。
     */
    public record DingTalkSnsUser(
            String unionId,
            String openId,
            String nick
    ) {}

    public DingTalkClient(DingTalkProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                .build();
    }

    public boolean isAvailable() {
        return properties.isConfigured();
    }

    public synchronized String getAccessToken() {
        TokenState state = tokenState;
        if (state != null && Instant.now().toEpochMilli() < state.expiresAtEpochMs()) {
            return state.accessToken();
        }
        if (!isAvailable()) {
            throw new DingTalkApiException("DingTalk integration is not configured");
        }
        String url = properties.getOapiBaseUrl() + "/gettoken?appkey="
                + urlencode(properties.getAppKey())
                + "&appsecret=" + urlencode(properties.getAppSecret());
        JsonNode body = readJson(exchange(HttpRequest.newBuilder(URI.create(url)).GET().build()));
        assertLegacyOk(body, "gettoken");
        String token = requiredText(body, "access_token", "gettoken");
        long expiresIn = body.path("expires_in").asLong(7200L);
        tokenState = new TokenState(token,
                Instant.now().toEpochMilli() + Math.max(60, expiresIn - TOKEN_REFRESH_MARGIN_SECONDS) * 1000L);
        return token;
    }

    public String getUserIdByMobile(String mobile) {
        JsonNode result = legacyPost(
                "/topapi/v2/user/getbymobile",
                Map.of("mobile", mobile),
                "getbymobile");
        return result == null ? null : textOrNull(result.path("userid"));
    }

    public DingTalkUserDetail getUserDetailByUserId(String dingTalkUserId) {
        JsonNode result = legacyPost(
                "/topapi/v2/user/get",
                Map.of("userid", dingTalkUserId),
                "user/get");
        if (result == null) {
            return null;
        }
        return new DingTalkUserDetail(
                textOrNull(result.path("userid")),
                textOrNull(result.path("unionid")),
                textOrNull(result.path("name")),
                textOrNull(result.path("mobile"))
        );
    }

    /**
     * Exchanges an H5 JSAPI authCode for the DingTalk userid of the logged-in user.
     */
    public String getUserIdByAuthCode(String authCode) {
        JsonNode result = legacyPost(
                "/topapi/v2/user/getuserinfo",
                Map.of("code", authCode),
                "getuserinfo");
        return result == null ? null : textOrNull(result.path("userid"));
    }

    /**
     * 扫码登录：临时授权码换用户身份。
     *
     * <p>接口：{@code POST /sns/getuserinfo_bycode?accessKey=..&timestamp=..&signature=..}，
     * 请求体 {@code {"tmp_auth_code": "..."}}，成功时 {@code user_info} 里有
     * {@code nick / unionid / openid}。
     *
     * <p>与免登的区别：免登走 {@code topapi/v2/user/getuserinfo}（access_token + 企业内 userid），
     * 扫码走 SNS 域（appKey + HMAC 签名 + 企业外身份），两者不能混用。
     *
     * <p>签名算法：{@code Base64(HmacSHA256(timestamp, appSecret))}，timestamp 取毫秒字符串。
     * **待钉钉后台确认**：该接口要求应用已在「登录与分享」里勾选扫码登录能力并配置回调域名，
     * 权限未开通时钉钉会返回 errcode 60011（无权限）或 60121，本方法统一抛
     * {@link DingTalkApiException}，由上层转成可读错误。
     *
     * @param authCode 钉钉回调带回的一次性授权码（tmp_auth_code）
     */
    public DingTalkSnsUser getSnsUserByAuthCode(String authCode) {
        if (authCode == null || authCode.isBlank()) {
            throw new DingTalkApiException("DingTalk sns/getuserinfo_bycode requires tmp_auth_code");
        }
        if (!isAvailable()) {
            throw new DingTalkApiException("DingTalk integration is not configured");
        }

        String timestamp = String.valueOf(System.currentTimeMillis());
        String url = properties.getOapiBaseUrl() + "/sns/getuserinfo_bycode"
                + "?accessKey=" + urlencode(properties.getAppKey())
                + "&timestamp=" + urlencode(timestamp)
                + "&signature=" + urlencode(signHmacSha256(timestamp, properties.getAppSecret()));

        JsonNode body;
        try {
            body = readJson(exchange(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(jsonBody(Map.of("tmp_auth_code", authCode.trim())))
                    .build()));
        } catch (DingTalkApiException ex) {
            throw new DingTalkApiException("DingTalk sns/getuserinfo_bycode call failed: " + ex.getMessage(), ex);
        }

        assertLegacyOk(body, "sns/getuserinfo_bycode");
        JsonNode userInfo = body.path("user_info");
        if (userInfo.isMissingNode() || !userInfo.isObject()) {
            throw new DingTalkApiException("DingTalk sns/getuserinfo_bycode response missing user_info");
        }
        String unionId = textOrNull(userInfo.path("unionid"));
        if (unionId == null) {
            throw new DingTalkApiException("DingTalk sns/getuserinfo_bycode response missing unionid");
        }
        return new DingTalkSnsUser(
                unionId,
                textOrNull(userInfo.path("openid")),
                textOrNull(userInfo.path("nick"))
        );
    }

    /**
     * 新版 OAuth2 扫码授权码换用户身份（2026-11-29 定稿路径）。
     *
     * 背景：授权页 login.dingtalk.com/oauth2/auth 发的 code 与旧免登码不通用——
     * 旧接口 sns/getuserinfo_bycode 会报 errcode=40078「不存在的临时授权码」
     * （2026-11-29 真机扫码实测）。正确链路：
     *   ① POST /v1.0/oauth2/userAccessToken：clientId+clientSecret+code+grantType 换用户票
     *   ② GET  /v1.0/contact/users/me（x-acs-dingtalk-access-token 头）→ unionId / nickName
     *
     * @param code 扫码授权页回跳带回的一次性授权码
     */
    public DingTalkSnsUser getSnsUserByQrCode(String code) {
        if (code == null || code.isBlank()) {
            throw new DingTalkApiException("DingTalk oauth2/userAccessToken requires code");
        }
        if (!isAvailable()) {
            throw new DingTalkApiException("DingTalk integration is not configured");
        }

        HttpRequest tokenReq = HttpRequest.newBuilder(URI.create(properties.getApiBaseUrl()
                + "/v1.0/oauth2/userAccessToken"))
                .header("Content-Type", "application/json")
                .POST(jsonBody(Map.of(
                        "clientId", properties.getAppKey(),
                        "clientSecret", properties.getAppSecret(),
                        "code", code.trim(),
                        "grantType", "authorization_code")))
                .build();
        JsonNode tokenBody;
        try {
            tokenBody = readJson(exchange(tokenReq));
        } catch (DingTalkApiException ex) {
            throw new DingTalkApiException("DingTalk oauth2/userAccessToken call failed: "
                    + ex.getMessage(), ex);
        }
        String userAccessToken = requiredText(tokenBody, "accessToken", "oauth2/userAccessToken");

        JsonNode me;
        try {
            me = readJson(exchange(HttpRequest.newBuilder(
                    URI.create(properties.getApiBaseUrl() + "/v1.0/contact/users/me"))
                    .header("x-acs-dingtalk-access-token", userAccessToken)
                    .GET()
                    .build()));
        } catch (DingTalkApiException ex) {
            throw new DingTalkApiException("DingTalk contact/users/me call failed: "
                    + ex.getMessage(), ex);
        }
        String unionId = textOrNull(me.path("unionId"));
        if (unionId == null) {
            throw new DingTalkApiException("DingTalk contact/users/me response missing unionId");
        }
        return new DingTalkSnsUser(
                unionId,
                textOrNull(me.path("openId")),
                textOrNull(me.path("nickName"))
        );
    }

    /**
     * 按 unionId 查企业内 userid。绑定表存的是 userid，扫码只拿得到 unionId，需要这一步换算。
     *
     * <p>接口：{@code POST /topapi/user/getbyunionid}，请求体 {@code {"unionid": "..."}}，
     * 成功时 {@code result.userid} 有值；查不到时钉钉返回 errcode 60121。
     */
    public String getUserIdByUnionId(String unionId) {
        if (unionId == null || unionId.isBlank()) {
            return null;
        }
        JsonNode result = legacyPost(
                "/topapi/user/getbyunionid",
                Map.of("unionid", unionId),
                "getbyunionid");
        return result == null ? null : textOrNull(result.path("userid"));
    }

    private static String signHmacSha256(String data, String secret) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.Base64.getEncoder()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException | java.security.InvalidKeyException ex) {
            throw new DingTalkApiException("Failed to sign DingTalk SNS request", ex);
        }
    }

    /**
     * 创建待办任务；传入 cardTypeKey 时待办以自定义卡片样式渲染
     * （原生完成按钮 + actionList 跳转按钮），cardData 提供内容区字段值。
     */
    public String createTodoTask(
            String unionId,
            String subject,
            String description,
            String appDetailUrl,
            String pcDetailUrl,
            List<String> executorUnionIds,
            String sourceId,
            int priority,
            String cardTypeKey,
            Map<String, String> cardData
    ) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("subject", subject);
        payload.put("content", description == null ? "" : description);
        // detailUrl 键名是 appUrl/pcUrl；pcUrl 传错（如 pcUri）会被降级为个人待办，卡片类型失效
        // appUrl 为移动端 https 深链，pcUrl 为 dingtalk:// AppLink（工作台全屏）
        payload.put("detailUrl", Map.of(
                "appUrl", appDetailUrl == null ? "" : appDetailUrl,
                "pcUrl", pcDetailUrl == null ? "" : pcDetailUrl
        ));
        payload.put("executorIds", executorUnionIds);
        payload.put("sourceId", sourceId);
        payload.put("priorities", priority);
        if (cardTypeKey != null && !cardTypeKey.isBlank()) {
            payload.put("cardTypeKey", cardTypeKey);
        }
        if (cardData != null && !cardData.isEmpty()) {
            payload.put("cardData", cardData);
        }
        JsonNode body = modernJson(
                HttpRequest.newBuilder()
                        .uri(URI.create(properties.getApiBaseUrl() + "/v1.0/todo/users/"
                                + urlencode(unionId) + "/tasks"))
                        .header("Content-Type", "application/json")
                        .POST(jsonBody(payload))
                        .build(),
                "todo-create");
        return requiredText(body, "id", "todo-create");
    }

    public boolean completeTodoTask(String unionId, String taskId) {
        List<Map<String, Object>> statusList = List.of(unionId).stream()
                .map(id -> Map.<String, Object>of("id", id, "isDone", true))
                .toList();
        JsonNode body = modernJson(
                HttpRequest.newBuilder()
                        .uri(URI.create(properties.getApiBaseUrl() + "/v1.0/todo/users/"
                                + urlencode(unionId) + "/tasks/" + urlencode(taskId)
                                + "/executorStatus"))
                        .header("Content-Type", "application/json")
                        .PUT(jsonBody(Map.of("executorStatusList", statusList)))
                        .build(),
                "todo-complete");
        return body.path("result").asBoolean(false);
    }

    private JsonNode legacyPost(String path, Map<String, Object> payload, String operation) {
        JsonNode body = readJson(exchange(HttpRequest.newBuilder()
                .uri(URI.create(properties.getOapiBaseUrl() + path
                        + "?access_token=" + urlencode(getAccessToken())))
                .header("Content-Type", "application/json")
                .POST(jsonBody(payload))
                .build()));
        assertLegacyOk(body, operation);
        return body.path("result").isMissingNode() ? null : body.path("result");
    }

    private JsonNode modernJson(HttpRequest request, String operation) {
        HttpRequest authorized = HttpRequest.newBuilder(request, (k, v) -> true)
                .header("x-acs-dingtalk-access-token", getAccessToken())
                .build();
        return readJson(exchange(authorized));
    }

    private HttpResponse<String> exchange(HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String snippet = response.body() == null ? "" : response.body();
                if (snippet.length() > 300) {
                    snippet = snippet.substring(0, 300);
                }
                throw new DingTalkApiException("DingTalk API HTTP " + response.statusCode()
                        + " for " + request.uri() + ": " + snippet);
            }
            return response;
        } catch (IOException ex) {
            throw new DingTalkApiException("DingTalk API call failed for " + request.uri(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DingTalkApiException("DingTalk API call interrupted", ex);
        }
    }

    private static HttpRequest.BodyPublisher jsonBody(Map<String, Object> payload) {
        try {
            return HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload),
                    StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Failed to serialize DingTalk request payload", ex);
        }
    }

    private static JsonNode readJson(HttpResponse<String> response) {
        try {
            return MAPPER.readTree(response.body() == null ? "" : response.body());
        } catch (IOException ex) {
            throw new DingTalkApiException("DingTalk API returned non-JSON payload", ex);
        }
    }

    private static void assertLegacyOk(JsonNode body, String operation) {
        int errcode = body.path("errcode").asInt(0);
        if (errcode != 0) {
            throw new DingTalkApiException("DingTalk API " + operation + " failed: errcode="
                    + errcode + ", errmsg=" + body.path("errmsg").asText(""));
        }
    }

    private static String requiredText(JsonNode body, String field, String operation) {
        String value = textOrNull(body.path(field));
        if (value == null) {
            throw new DingTalkApiException("DingTalk API " + operation + " response missing field: " + field);
        }
        return value;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String text = node.asText("");
        return text.isBlank() ? null : text;
    }

    private static String urlencode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
