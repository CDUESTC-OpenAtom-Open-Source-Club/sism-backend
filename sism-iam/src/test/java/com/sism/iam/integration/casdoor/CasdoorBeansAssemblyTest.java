package com.sism.iam.integration.casdoor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Casdoor 相关 Bean 的容器装配冒烟测试：CasdoorClient 有两个构造器，
 * 生产构造器必须带 @Autowired 才能让 Spring 正确选择；本测试只搭最小上下文，
 * 不连数据库、不发网络请求。
 */
@DisplayName("Casdoor 相关 Bean 的 Spring 装配冒烟")
class CasdoorBeansAssemblyTest {

    @Test
    @DisplayName("多构造器的 CasdoorClient 能被容器按生产构造器装配")
    void contextWiresCasdoorClient() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(CasdoorProperties.class);
            context.register(CasdoorClient.class);
            // 守卫不是 Spring 管理的 Bean（由 CasdoorClient 自己 new），且两个构造器均未标注主构造器，
            // 直接 register 会因缺少无参构造而失败；这里用工厂方式注册，仅为覆盖装配路径。
            context.registerBean(CasdoorEndpointGuard.class,
                    () -> new CasdoorEndpointGuard(context.getBean(CasdoorProperties.class)));
            context.refresh();

            assertNotNull(context.getBean(CasdoorProperties.class));
            assertNotNull(context.getBean(CasdoorEndpointGuard.class));
            assertNotNull(context.getBean(CasdoorClient.class), "CasdoorClient 必须能按生产构造器被容器装配");
        }
    }
}
