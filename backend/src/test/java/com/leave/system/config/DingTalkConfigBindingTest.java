package com.leave.system.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通知开关的三种配置方式都要能生效 —— 试发能不能配上, 取决于属性名绑定对不对:
 * yml / 命令行参数 / 环境变量。这里用 Spring Boot 的 Binder 做和真实启动同样的绑定。
 */
class DingTalkConfigBindingTest {

    private static DingTalkConfig bind(PropertySource<?>... sources) {
        MutablePropertySources all = new MutablePropertySources();
        for (PropertySource<?> s : sources) {
            all.addLast(s);
        }
        return new Binder(ConfigurationPropertySources.from(all))
                .bind("dingtalk", DingTalkConfig.class)
                .orElseGet(DingTalkConfig::new);
    }

    @Test
    @DisplayName("不配置任何东西: 默认关闭, 白名单为空 (上线即安全)")
    void defaultsAreOff() {
        DingTalkConfig c = bind(new MapPropertySource("empty", Collections.emptyMap()));
        assertFalse(c.isNotifyEnabled());
        assertTrue(c.getNotifyTestUserids().isEmpty());
    }

    @Test
    @DisplayName("notify-link: 默认为空; 命令行和 yml 都能绑定, 地址里的 # 不被当成注释截断")
    void notifyLinkBinding() throws Exception {
        assertEquals("", bind(new MapPropertySource("empty", Collections.emptyMap())).getNotifyLink());
        assertEquals("查看年假", bind(new MapPropertySource("empty", Collections.emptyMap())).getNotifyLinkTitle());

        String link = "http://lm.yuanw.tech/login#/dashboard";
        Map<String, Object> cli = new java.util.HashMap<>();
        cli.put("dingtalk.notify-link", link);
        assertEquals(link, bind(new MapPropertySource("cli", cli)).getNotifyLink());

        String yml = "dingtalk:\n notify-link: \"" + link + "\"\n";
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
                .load("t", new ByteArrayResource(yml.getBytes()));
        assertEquals(link, bind(loaded.toArray(new PropertySource<?>[0])).getNotifyLink());
    }

    @Test
    @DisplayName("项目自带的 application.yml: 通知已启用且带跳转地址, 试发白名单必须为空, 同步回看天数等已有配置没绑坏")
    void shippedApplicationYmlEnablesNotifyForEveryone() throws Exception {
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("src/main/resources/application.yml"));
        DingTalkConfig c = bind(loaded.toArray(new PropertySource<?>[0]));
        assertTrue(c.isNotifyEnabled(), "上线配置应启用通知");
        assertTrue(c.getNotifyTestUserids().isEmpty(), "试发白名单不能进到打包的配置里, 否则只有名单里的人收得到");
        assertEquals("http://lm.yuanw.tech/login#/dashboard", c.getNotifyLink());
        assertEquals("查看年假", c.getNotifyLinkTitle());
        assertEquals(27, c.getSyncLookbackDays());
    }

    @Test
    @DisplayName("yml 写法: notify-enabled + 逗号分隔的 notify-test-userids")
    void ymlStyle() throws Exception {
        String yml = "dingtalk:\n notify-enabled: true\n notify-test-userids: abc123, def456\n";
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
                .load("t", new ByteArrayResource(yml.getBytes()));
        DingTalkConfig c = bind(loaded.toArray(new PropertySource<?>[0]));
        assertTrue(c.isNotifyEnabled());
        assertEquals(Arrays.asList("abc123", "def456"), c.getNotifyTestUserids());
    }

    @Test
    @DisplayName("命令行参数写法: --dingtalk.notify-enabled=true --dingtalk.notify-test-userids=a,b")
    void commandLineStyle() {
        Map<String, Object> args = new HashMap<>();
        args.put("dingtalk.notify-enabled", "true");
        args.put("dingtalk.notify-test-userids", "a,b");
        DingTalkConfig c = bind(new MapPropertySource("cmd", args));
        assertTrue(c.isNotifyEnabled());
        assertEquals(Arrays.asList("a", "b"), c.getNotifyTestUserids());
    }

    @Test
    @DisplayName("环境变量写法: DINGTALK_NOTIFYENABLED / DINGTALK_NOTIFYTESTUSERIDS (连字符去掉, 点换下划线)")
    void environmentVariableStyle() {
        Map<String, Object> env = new HashMap<>();
        env.put("DINGTALK_NOTIFYENABLED", "true");
        env.put("DINGTALK_NOTIFYTESTUSERIDS", "a,b");
        DingTalkConfig c = bind(systemEnv(env));
        assertTrue(c.isNotifyEnabled());
        assertEquals(Arrays.asList("a", "b"), c.getNotifyTestUserids());
    }

    @Test
    @DisplayName("环境变量带下划线的写法 DINGTALK_NOTIFY_ENABLED 也能生效吗 (记录事实, 决定文档里怎么写)")
    void environmentVariableWithUnderscoreBetweenWords() {
        Map<String, Object> env = new HashMap<>();
        env.put("DINGTALK_NOTIFY_ENABLED", "true");
        env.put("DINGTALK_NOTIFY_TEST_USERIDS", "a,b");
        DingTalkConfig c = bind(systemEnv(env));
        System.out.println("[env 带下划线写法] enabled=" + c.isNotifyEnabled() + " userids=" + c.getNotifyTestUserids());
    }

    /** Spring 只对名字恰为 systemEnvironment 的属性源应用「环境变量 -> 属性名」的映射规则 */
    private static PropertySource<?> systemEnv(Map<String, Object> env) {
        return new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env);
    }
}
