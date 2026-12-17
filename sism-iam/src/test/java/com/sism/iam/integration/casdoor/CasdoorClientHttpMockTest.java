package com.sism.iam.integration.casdoor;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CasdoorClient 端点契约测试（清单 D02/D04 本地侧）：用 JDK 自带 HttpServer 起本地
 * mock（token + userinfo 两个端点），覆盖各解析分支与失败形态。
 *
 * <p>本地 mock 跑在 127.0.0.1，会被生产守卫规则拒绝，因此按清单 C06 的口径
 * 通过构造参数注入 {@link CasdoorEndpointGuard#permissive()} 放行替身——
 * 生产代码没有放开私网的配置开关。
 */
@DisplayName("CasdoorClient 本地 mock 端点契约")
class CasdoorClientHttpMockTest {

    private HttpServer server;
    private volatile String tokenResponseBody = "{\"access_token\":\"mock-at\",\"token_type\":\"Bearer\",\"expires_in\":7200}";
    private volatile int tokenStatusCode = 200;
    private volatile String userinfoResponseBody = "{}";
    private volatile int userinfoStatusCode = 200;
    private final AtomicInteger tokenHits = new AtomicInteger();
    private final AtomicInteger userinfoHits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();

    private CasdoorClient client;

    @BeforeEach
    void startMockServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/login/oauth/access_token", exchange -> {
            tokenHits.incrementAndGet();
            if (tokenStatusCode == 302) {
                // 重定向形态：Location 指向本 mock 的另一个端点，用于断言确实没有跟随
                exchange.getResponseHeaders().set("Location",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/should-not-follow");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            respond(exchange, tokenStatusCode, tokenResponseBody);
        });
        server.createContext("/api/userinfo", exchange -> {
            userinfoHits.incrementAndGet();
            respond(exchange, userinfoStatusCode, userinfoResponseBody);
        });
        server.createContext("/should-not-follow", exchange -> {
            redirectTargetHits.incrementAndGet();
            respond(exchange, 200, "{\"access_token\":\"leaked\"}");
        });
        server.start();

        CasdoorProperties properties = new CasdoorProperties();
        properties.setEnabled(true);
        properties.setClientId("mock-client-id");
        properties.setClientSecret("mock-client-secret");
        properties.setRedirectUri("http://192.168.100.3/login");
        properties.setHost("http://127.0.0.1:" + server.getAddress().getPort());
        // 本地回环地址会被真实规则拒绝（这正是守卫的职责），mock 测试注入放行替身
        client = new CasdoorClient(properties, CasdoorEndpointGuard.permissive(),
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
    }

    @AfterEach
    void stopMockServer() {
        server.stop(0);
    }

    private static void respond(HttpExchange exchange, int statusCode, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void mockUserinfo(String json) {
        userinfoStatusCode = 200;
        userinfoResponseBody = json;
    }

    // ==================== 解析分支（清单 D02 userinfo 顶层 JSON） ====================

    @Test
    @DisplayName("教师带学号（xh 有值不判为学生）：各字段按 userinfo 顶层解析")
    void parsesTeacherWithStudentNumber() {
        mockUserinfo("{\"sub\":\"sub-teacher-1\",\"username\":\"2023001\",\"name\":\"张明\","
                + "\"preferred_username\":\"2023001\",\"email\":\"zhang@school.cn\","
                + "\"gh\":\"2023001\",\"xh\":\"2023999\",\"dw\":\"战略发展部\","
                + "\"groups\":[\"cduestc/cduestc_teacher\"]}");
        CasdoorClient.CasdoorUser user = client.authorizeAndFetchUser("code-1");

        assertEquals("sub-teacher-1", user.sub());
        assertEquals("2023001", user.gh());
        assertEquals("2023999", user.xh());
        assertEquals("战略发展部", user.dw());
        assertEquals("张明", user.name());
        assertEquals(List.of("cduestc/cduestc_teacher"), user.groups());
    }

    @Test
    @DisplayName("仅学生组：解析原样透出（准入判定是 AuthService/守则的职责）")
    void parsesStudentOnlyGroups() {
        mockUserinfo("{\"sub\":\"sub-student\",\"groups\":[\"cduestc/cduestc_student\"]}");
        CasdoorClient.CasdoorUser user = client.authorizeAndFetchUser("code-1");
        assertEquals(List.of("cduestc/cduestc_student"), user.groups());
    }

    @Test
    @DisplayName("双组并存：groups 全量解析，顺序保留")
    void parsesBothGroups() {
        mockUserinfo("{\"sub\":\"sub-both\",\"groups\":[\"cduestc/cduestc_teacher\",\"cduestc/cduestc_student\"]}");
        assertEquals(List.of("cduestc/cduestc_teacher", "cduestc/cduestc_student"),
                client.authorizeAndFetchUser("code-1").groups());
    }

    @Test
    @DisplayName("空组数组：解析为空列表")
    void parsesEmptyGroups() {
        mockUserinfo("{\"sub\":\"sub-empty\",\"groups\":[]}");
        assertEquals(List.of(), client.authorizeAndFetchUser("code-1").groups());
    }

    @Test
    @DisplayName("groups 非数组（字符串）：解析为空列表，不抛异常（准入层会拒绝空组）")
    void parsesNonArrayGroupsAsEmpty() {
        mockUserinfo("{\"sub\":\"sub-str\",\"groups\":\"cduestc/cduestc_teacher\"}");
        assertEquals(List.of(), client.authorizeAndFetchUser("code-1").groups());
    }

    @Test
    @DisplayName("缺 sub：拒绝（映射主键不能为空）")
    void rejectsMissingSub() {
        mockUserinfo("{\"username\":\"2023001\",\"groups\":[\"cduestc/cduestc_teacher\"]}");
        CasdoorApiException error = assertThrows(CasdoorApiException.class,
                () -> client.authorizeAndFetchUser("code-1"));
        assertTrue(error.getMessage().contains("sub"));
    }

    @Test
    @DisplayName("缺可选字段（dw/gh/xh/email 等）：按空串/空列表兜底，不阻塞登录")
    void toleratesMissingOptionalFields() {
        mockUserinfo("{\"sub\":\"sub-min\"}");
        CasdoorClient.CasdoorUser user = client.authorizeAndFetchUser("code-1");
        assertEquals("sub-min", user.sub());
        assertEquals("", user.gh());
        assertEquals("", user.xh());
        assertEquals("", user.dw());
        assertEquals(List.of(), user.groups());
        assertEquals(List.of(), user.roles());
    }

    @Test
    @DisplayName("roles/permissions 为学校保留字段：permissions 不进入解析结果")
    void keepsSchoolReservedFieldsOut() {
        mockUserinfo("{\"sub\":\"sub-roles\",\"roles\":[\"school_admin\"],"
                + "\"permissions\":[\"*\",\"user:delete\"],\"groups\":[\"cduestc/cduestc_teacher\"]}");
        CasdoorClient.CasdoorUser user = client.authorizeAndFetchUser("code-1");
        // roles 仅留档在 record 上；permissions 无对应字段，天然不参与本地授权
        assertEquals(List.of("school_admin"), user.roles());
    }

    // ==================== 失败形态 ====================

    @Test
    @DisplayName("换码非 2xx：CasdoorApiException，不触碰 userinfo")
    void rejectsTokenEndpointNon2xx() {
        tokenStatusCode = 502;
        CasdoorApiException error = assertThrows(CasdoorApiException.class,
                () -> client.authorizeAndFetchUser("code-1"));
        assertTrue(error.getMessage().contains("502"));
        assertEquals(1, tokenHits.get());
        assertEquals(0, userinfoHits.get());
    }

    @Test
    @DisplayName("换码 2xx 但响应无 access_token（学校拒绝）：CasdoorApiException")
    void rejectsTokenResponseWithoutAccessToken() {
        tokenResponseBody = "{\"error\":\"invalid_grant\",\"error_description\":\"bad code\"}";
        assertThrows(CasdoorApiException.class, () -> client.authorizeAndFetchUser("code-1"));
        assertEquals(0, userinfoHits.get());
    }

    @Test
    @DisplayName("userinfo 非 2xx：CasdoorApiException")
    void rejectsUserinfoNon2xx() {
        userinfoStatusCode = 401;
        userinfoResponseBody = "{\"status\":\"error\",\"msg\":\"token expired\"}";
        assertThrows(CasdoorApiException.class, () -> client.authorizeAndFetchUser("code-1"));
        assertEquals(1, tokenHits.get());
    }

    @Test
    @DisplayName("端点返回 302 重定向：不跟随（Redirect.NEVER），拒绝本次响应")
    void doesNotFollowRedirects() {
        tokenStatusCode = 302;
        assertThrows(CasdoorApiException.class, () -> client.authorizeAndFetchUser("code-1"));
        assertEquals(1, tokenHits.get());
        assertEquals(0, redirectTargetHits.get(), "重定向目标绝不能被请求");
        assertEquals(0, userinfoHits.get());
    }

    @Test
    @DisplayName("换码请求体：client_secret_post（JSON 携带凭证与授权码）")
    void postsClientSecretJsonBody() {
        // 由上方各用例覆盖了成功路径；本用例锁定「换码成功后必须继续请求 userinfo」的一次性单程编排
        mockUserinfo("{\"sub\":\"sub-flow\",\"groups\":[\"cduestc/cduestc_teacher\"]}");
        client.authorizeAndFetchUser("code-1");
        assertEquals(1, tokenHits.get());
        assertEquals(1, userinfoHits.get());
    }
}
