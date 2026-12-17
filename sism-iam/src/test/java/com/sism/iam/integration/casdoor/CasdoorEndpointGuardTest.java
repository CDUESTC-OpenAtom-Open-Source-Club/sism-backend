package com.sism.iam.integration.casdoor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出站守卫（清单 C06）：协议/主机/解析地址三类校验。
 * 地址一律用 InetAddress 字面量构造，不依赖外网 DNS。
 */
@DisplayName("Casdoor 出站主机守卫")
class CasdoorEndpointGuardTest {

    private static CasdoorEndpointGuard guardWith(InetAddress[]... resolvedPerLookup) {
        AtomicInteger calls = new AtomicInteger();
        List<InetAddress[]> lookups = List.of(resolvedPerLookup);
        return new CasdoorEndpointGuard(properties(), host -> {
            int index = calls.getAndIncrement();
            if (index >= lookups.size()) {
                throw new UnknownHostException(host);
            }
            return lookups.get(index);
        });
    }

    private static CasdoorProperties properties() {
        CasdoorProperties properties = new CasdoorProperties();
        properties.setHost("https://cas.cduestc.cn");
        return properties;
    }

    // ==================== 协议与主机 ====================

    @Test
    @DisplayName("配置主机的 https URL 且解析为公网地址：放行")
    void acceptsConfiguredPublicHost() {
        CasdoorEndpointGuard guard = guardWith(addresses("93.184.216.34"));
        assertDoesNotThrow(() -> guard.check("https://cas.cduestc.cn/api/userinfo"));
    }

    @Test
    @DisplayName("ftp/file 等非 http(s) 协议：拒绝")
    void rejectsNonHttpSchemes() {
        CasdoorEndpointGuard guard = guardWith(addresses("93.184.216.34"));
        assertThrows(CasdoorApiException.class, () -> guard.check("ftp://cas.cduestc.cn/x"));
        assertThrows(CasdoorApiException.class, () -> guard.check("file:///etc/passwd"));
        assertThrows(CasdoorApiException.class, () -> guard.check("javascript:alert(1)"));
    }

    @Test
    @DisplayName("主机与配置不一致（含子域伪装）：拒绝，不发起解析")
    void rejectsForeignHosts() {
        CasdoorEndpointGuard guard = guardWith(addresses("93.184.216.34"));
        assertThrows(CasdoorApiException.class, () -> guard.check("https://evil.example.com/api/userinfo"));
        assertThrows(CasdoorApiException.class,
                () -> guard.check("https://cas.cduestc.cn.evil.example.com/api/userinfo"));
        assertThrows(CasdoorApiException.class, () -> guard.check("https://cas.cduestc.cn:8443/api/userinfo"));
    }

    @Test
    @DisplayName("主机名大小写与末尾点视为同一主机")
    void normalizesHostName() {
        CasdoorEndpointGuard guard = guardWith(addresses("93.184.216.34"));
        assertDoesNotThrow(() -> guard.check("https://CAS.CDUESTC.CN./api/userinfo"));
    }

    @Test
    @DisplayName("主机解析失败：拒绝")
    void rejectsUnresolvableHost() {
        CasdoorEndpointGuard guard = new CasdoorEndpointGuard(properties(), host -> {
            throw new UnknownHostException(host);
        });
        assertThrows(CasdoorApiException.class, () -> guard.check("https://cas.cduestc.cn/api/userinfo"));
    }

    // ==================== IPv4 受限段 ====================

    @Test
    @DisplayName("IPv4 私有/保留段逐类拒绝（10/8、172.16/12、192.168/16、CGNAT、0/8、127/8、169.254/16、192.0.0.0/24、198.18/15、240/4、组播）")
    void rejectsRestrictedIpv4Ranges() {
        String[] blocked = {
                "10.1.2.3",          // 10/8
                "172.16.0.1",        // 172.16/12 下界
                "172.31.255.255",    // 172.16/12 上界
                "192.168.1.1",       // 192.168/16
                "100.64.0.1",        // CGNAT 下界
                "100.127.255.255",   // CGNAT 上界
                "0.0.0.0",           // 0/8 任意本地
                "0.1.2.3",           // 0/8
                "127.0.0.1",         // 环回
                "127.8.8.8",         // 127/8
                "169.254.1.1",       // 链路本地
                "192.0.0.1",         // 192.0.0.0/24
                "198.18.0.1",        // 198.18/15 下界
                "198.19.255.255",    // 198.18/15 上界
                "240.0.0.1",         // 240/4
                "255.255.255.255",   // 广播
                "224.0.0.1"          // 组播
        };
        for (String literal : blocked) {
            CasdoorEndpointGuard guard = guardWith(addresses(literal));
            assertThrows(CasdoorApiException.class,
                    () -> guard.check("https://cas.cduestc.cn/api/userinfo"),
                    "应拒绝 " + literal);
        }
    }

    @Test
    @DisplayName("CGNAT 边界外（100.63/100.128）与 172.15/172.32 不误伤受限段判定本身")
    void ipv4BoundaryPrecision() {
        // 这些地址不在受限段：作为字面量判定应放行（此处只验证纯函数判定）
        for (String literal : new String[]{"100.63.255.255", "100.128.0.0", "172.15.255.255", "172.32.0.1",
                "192.167.255.255", "192.0.1.1", "198.20.0.1", "8.8.8.8"}) {
            InetAddress address = literalAddress(literal);
            assertTrue(CasdoorEndpointGuard.isAllowedAddress(address), "不应误拒 " + literal);
        }
        for (String literal : new String[]{"100.64.0.0", "100.127.255.255", "172.16.0.0", "172.31.255.255",
                "192.168.255.255", "192.0.0.0"}) {
            InetAddress address = literalAddress(literal);
            assertTrue(!CasdoorEndpointGuard.isAllowedAddress(address), "应拒绝 " + literal);
        }
    }

    @Test
    @DisplayName("解析出多个地址时，只要有一个受限就整体拒绝（all-or-nothing）")
    void rejectsWhenAnyResolvedAddressIsRestricted() {
        CasdoorEndpointGuard guard = guardWith(addresses("93.184.216.34", "10.0.0.9"));
        assertThrows(CasdoorApiException.class, () -> guard.check("https://cas.cduestc.cn/api/userinfo"));
    }

    // ==================== IPv6 ====================

    @Test
    @DisplayName("IPv6 环回/ULA/链路本地/站点本地/组播/未指定：拒绝")
    void rejectsRestrictedIpv6() {
        String[] blocked = {
                "::1",               // 环回
                "::",                // 未指定
                "fc00::1",           // ULA fc00::/7
                "fd12:3456:789a::1", // ULA 随机
                "fe80::1",           // 链路本地
                "febf::1",           // 链路本地上界
                "fec0::1",           // 站点本地
                "ff02::1",           // 组播
                "::ffff:0:0"         // 映射形式的 0.0.0.0
        };
        for (String literal : blocked) {
            CasdoorEndpointGuard guard = guardWith(addresses(literal));
            assertThrows(CasdoorApiException.class,
                    () -> guard.check("https://cas.cduestc.cn/api/userinfo"),
                    "应拒绝 " + literal);
        }
    }

    @Test
    @DisplayName("IPv4 映射地址按内嵌 IPv4 重判：公网内嵌放行、私网内嵌拒绝")
    void rechecksIpv4MappedInnerAddress() {
        assertTrue(CasdoorEndpointGuard.isAllowedAddress(literalAddress("::ffff:8.8.8.8")));
        assertTrue(!CasdoorEndpointGuard.isAllowedAddress(literalAddress("::ffff:10.0.0.1")));
        assertTrue(!CasdoorEndpointGuard.isAllowedAddress(literalAddress("::ffff:192.168.1.1")));
        assertTrue(!CasdoorEndpointGuard.isAllowedAddress(literalAddress("::ffff:127.0.0.1")));
    }

    @Test
    @DisplayName("公网 IPv6 放行（2000::/3 常规单播）")
    void acceptsPublicIpv6() {
        assertTrue(CasdoorEndpointGuard.isAllowedAddress(literalAddress("2606:2800:220:1:248:1893:25c8:193")));
        assertTrue(CasdoorEndpointGuard.isAllowedAddress(literalAddress("2001:db8::1")));
    }

    // ==================== permissive 测试替身 ====================

    @Test
    @DisplayName("permissive 替身放行本地 mock 地址（仅测试用，生产走真实构造）")
    void permissiveDoubleSkipsAllChecks() {
        assertDoesNotThrow(() -> CasdoorEndpointGuard.permissive().check("http://127.0.0.1:8081/api/userinfo"));
    }

    // ==================== 工具 ====================

    private static InetAddress[] addresses(String... literals) {
        InetAddress[] result = new InetAddress[literals.length];
        for (int i = 0; i < literals.length; i++) {
            result[i] = literalAddress(literals[i]);
        }
        return result;
    }

    private static InetAddress literalAddress(String literal) {
        try {
            // 字面量构造：JDK 对 IP 字面量不做 DNS 查询
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("测试字面量构造失败: " + literal, e);
        }
    }
}
