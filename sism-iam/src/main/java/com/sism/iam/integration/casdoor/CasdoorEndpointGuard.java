package com.sism.iam.integration.casdoor;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;

/**
 * Casdoor 出站请求守卫（清单 C06）：后端只允许向「配置的学校 Casdoor 主机 + 公网地址」
 * 发起 http/https 请求，发送前逐项校验，任何一项不过即拒绝（fail closed）。
 *
 * <p>校验项：
 * <ol>
 *   <li>协议只允许 https/http（禁 file/ftp/jar 等其他 scheme）；</li>
 *   <li>URL 主机必须与配置的 app.casdoor.host 主机完全一致（忽略大小写与末尾点）；</li>
 *   <li>主机解析出的<strong>全部</strong>地址中只要有一个落在受限段就拒绝——
 *       localhost/环回/任意本地/链路本地/站点本地/IPv6 ULA(fc00::/7)/组播，
 *       以及 IPv4 的 10/8、172.16/12、192.168/16、CGNAT 100.64/10、0/8、127/8、
 *       169.254/16、192.0.0.0/24、198.18/15、240/4（含 255.255.255.255 广播），
 *       IPv4 映射地址（::ffff:0:0/96）按内嵌 IPv4 重新判定，::/8 整段保守拒绝；</li>
 *   <li>解析失败（UnknownHostException）视为不通过。</li>
 * </ol>
 *
 * <p>重定向防护在 {@link CasdoorClient} 侧：HttpClient 固定 Redirect.NEVER，
 * 不跟随任何跳转，因此不存在「绕过本守卫的后续跳」。
 *
 * <p>单测用 {@link #permissive()} 放行替身起本地 mock server（127.0.0.1）——
 * 这是测试专用的构造参数注入，<strong>不提供</strong>生产环境放开私网的配置开关。
 */
public class CasdoorEndpointGuard {

    /** 主机名 → 地址解析（可注入替换，单测用字面量地址、不查 DNS）。 */
    @FunctionalInterface
    public interface AddressResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final AddressResolver SYSTEM_RESOLVER = InetAddress::getAllByName;

    /** 生产构造：按系统 DNS 解析。 */
    public CasdoorEndpointGuard(CasdoorProperties properties) {
        this(properties, SYSTEM_RESOLVER);
    }

    /** 测试构造：注入解析器后可用 InetAddress 字面量验证地址判定，不依赖外网 DNS。 */
    public CasdoorEndpointGuard(CasdoorProperties properties, AddressResolver resolver) {
        this.resolver = resolver;
        String configuredHost = properties == null ? null : properties.getHost();
        this.allowedHost = normalizeHost(extractHostname(configuredHost));
        this.allowedPort = extractPort(configuredHost);
    }

    /** 仅限单测本地 mock server 使用：跳过全部校验，生产代码禁止引用。 */
    public static CasdoorEndpointGuard permissive() {
        return new CasdoorEndpointGuard(null, host -> new InetAddress[0]) {
            @Override
            public void check(String url) {
                // 测试替身：放行一切（本地 mock 跑在 127.0.0.1，会被真实规则拒绝）
            }
        };
    }

    private final AddressResolver resolver;
    private final String allowedHost;
    /** 配置 host 声明的端口（-1 = 协议默认端口，https→443 / http→80）。 */
    private final int allowedPort;

    /** 请求发出前的最后一道闸：不过即抛 {@link CasdoorApiException}（对外归一为换码失败口径）。 */
    public void check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw reject("出站地址不是合法 URL");
        }
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw reject("出站协议必须是 https/http: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || !normalizeHost(host).equals(allowedHost)) {
            throw reject("出站主机与配置的学校 Casdoor 主机不一致");
        }
        if (effectivePort(uri) != allowedEffectivePort(scheme)) {
            throw reject("出站端口与配置的学校 Casdoor 服务不一致");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw reject("出站主机无法解析");
        }
        if (addresses == null || addresses.length == 0) {
            throw reject("出站主机没有可用解析地址");
        }
        for (InetAddress address : addresses) {
            if (!isAllowedAddress(address)) {
                throw reject("出站主机解析到受限地址: " + address.getHostAddress());
            }
        }
    }

    private int allowedEffectivePort(String urlScheme) {
        if (allowedPort != -1) {
            return allowedPort;
        }
        // 配置未写端口：按 URL 实际协议的默认端口对齐（https→443 / http→80）
        return "https".equalsIgnoreCase(urlScheme) ? 443 : 80;
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() == -1
                ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80)
                : uri.getPort();
    }

    /** 单地址判定：true=可放行。纯函数，便于对字面量地址逐类单测。 */
    public static boolean isAllowedAddress(InetAddress address) {
        if (address instanceof Inet4Address ipv4) {
            return isAllowedIpv4(ipv4.getAddress());
        }
        if (address instanceof Inet6Address ipv6) {
            byte[] bytes = ipv6.getAddress();
            // IPv4 映射地址（::ffff:0:0/96）按内嵌 IPv4 重新判定，防止用 v6 壳绕过 v4 黑名单
            if (isIpv4Mapped(bytes)) {
                return isAllowedIpv4(Arrays.copyOfRange(bytes, 12, 16));
            }
            return isAllowedIpv6(bytes);
        }
        return false;
    }

    private static boolean isAllowedIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;
        if (b0 == 0) {
            return false;                                   // 0/8（含 0.0.0.0）
        }
        if (b0 == 10) {
            return false;                                   // 10/8 私有
        }
        if (b0 == 127) {
            return false;                                   // 127/8 环回
        }
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return false;                                   // 100.64/10 CGNAT
        }
        if (b0 == 169 && b1 == 254) {
            return false;                                   // 169.254/16 链路本地
        }
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return false;                                   // 172.16/12 私有
        }
        if (b0 == 192 && b1 == 168) {
            return false;                                   // 192.168/16 私有
        }
        if (b0 == 192 && b1 == 0 && b2 == 0) {
            return false;                                   // 192.0.0.0/24 IETF 协议分配
        }
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return false;                                   // 198.18/15 基准测试保留
        }
        if (b0 >= 224) {
            return false;                                   // 224/4 组播 + 240/4 保留（含广播）
        }
        return true;
    }

    private static boolean isAllowedIpv6(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        if (b0 == 0) {
            return false;                                   // ::/8：含 ::、::1、IPv4 兼容段与 NAT64 64:ff9b::/32 前段，整段保守拒绝
        }
        if (b0 == 0xFC || b0 == 0xFD) {
            return false;                                   // fc00::/7 ULA
        }
        if (b0 == 0xFE) {
            int low2 = b1 >>> 6;
            if (low2 == 0b10) {
                return false;                               // fe80::/10 链路本地
            }
            if (low2 == 0b11) {
                return false;                               // fec0::/10 站点本地
            }
        }
        if (b0 == 0xFF) {
            return false;                                   // ff00::/8 组播
        }
        return true;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        // 仅 ::ffff:0:0/96（前 10 字节 0、第 11/12 字节 0xff）算 IPv4 映射；
        // ::a.b.c.d 形式的 IPv4 兼容段已废弃，不按内嵌 v4 放行（isAllowedIpv6 的 ::/8 规则会拒掉）
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
    }

    /** 配置 host 形如 https://cas.cduestc.cn（可能带端口），取纯主机名。 */
    private static String extractHostname(String configuredHost) {
        if (configuredHost == null || configuredHost.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(configuredHost.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost();
        if (host == null) {
            // 配置缺 scheme（如 cas.cduestc.cn）时的兜底解析
            String candidate = configuredHost.trim();
            int schemeEnd = candidate.indexOf("://");
            if (schemeEnd >= 0) {
                candidate = candidate.substring(schemeEnd + 3);
            }
            int pathStart = candidate.indexOf('/');
            host = pathStart >= 0 ? candidate.substring(0, pathStart) : candidate;
            int portStart = host.indexOf(':');
            if (portStart >= 0) {
                host = host.substring(0, portStart);
            }
        }
        return host;
    }

    /** 配置 host 声明的端口；没写端口或解析不出时为 -1（按协议默认端口处理）。 */
    private static int extractPort(String configuredHost) {
        if (configuredHost == null || configuredHost.isBlank()) {
            return -1;
        }
        try {
            int port = URI.create(configuredHost.trim()).getPort();
            return port == -1 ? -1 : port;
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        // DNS 末尾点等价于根，视为同一主机
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static CasdoorApiException reject(String reason) {
        // 原因只进日志链路（AuthService 归一为统一文案），不回前端
        return new CasdoorApiException("出站请求被拒绝: " + reason);
    }
}
