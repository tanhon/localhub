package com.localhub.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用临时假凭据验证本地私有配置加载，不读取项目根目录中的真实密码或连接数据库
 */
class LocalPrivateConfigurationTest {
    private static final String PRIVATE_IMPORT = "optional:file:./application-secret.yml";

    @TempDir
    Path directory;

    @Test
    @DisplayName("只有local配置导入项目目录中的可选私有文件，默认配置不导入")
    void localProfile_shouldImportOptionalPrivateFileOutsideClasspath() throws IOException {
        var loader = new YamlPropertySourceLoader();
        var local = loader.load("local-profile", new ClassPathResource("application-local.yml"))
                .getFirst();
        var base = loader.load("base", new ClassPathResource("application.yml")).getFirst();

        assertEquals(PRIVATE_IMPORT, local.getProperty("spring.config.import"));
        assertEquals("${LOCALHUB_DB_PASSWORD}", local.getProperty("spring.datasource.password"));
        assertNull(base.getProperty("spring.config.import"));
    }

    @Test
    @DisplayName("没有运行环境变量时，从导入的私有YAML解析数据库账号和密码")
    void localProfile_shouldResolvePrivateConfiguration() throws IOException {
        prepareFakeCredentials();

        runner().run(context -> {
            assertNull(context.getStartupFailure());
            var environment = context.getEnvironment();
            assertEquals("local-test-user", environment.getProperty("spring.datasource.username"));
            assertEquals("test-only-password", environment.getProperty("spring.datasource.password"));
        });
    }

    @Test
    @DisplayName("运行环境变量优先于私有YAML中的默认值")
    void localProfile_shouldPreferRuntimeEnvironment() throws IOException {
        prepareFakeCredentials();

        runner().withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("test-runtime-environment", Map.of(
                        "LOCALHUB_DB_USERNAME", "runtime-test-user",
                        "LOCALHUB_DB_PASSWORD", "runtime-test-password"
                ))
        )).run(context -> {
            assertNull(context.getStartupFailure());
            var environment = context.getEnvironment();
            assertEquals("runtime-test-user", environment.getProperty("spring.datasource.username"));
            assertEquals("runtime-test-password", environment.getProperty("spring.datasource.password"));
        });
    }

    @Test
    @DisplayName("私有文件缺失时可跳过导入，不把它变成所有环境的必需文件")
    void localProfile_shouldAllowMissingPrivateFile() throws IOException {
        runner().run(context -> {
            assertNull(context.getStartupFailure());
            assertEquals("root", context.getEnvironment().getProperty("spring.datasource.username"));
            // 本测试不启动数据源，允许缺少文件不代表无凭据也能连接MySQL
            assertNull(context.getEnvironment().getProperty("LOCALHUB_DB_PASSWORD"));
        });
    }

    /**
     * 复制公开配置到临时目录，仅替换导入路径，避免测试读取开发者的私有文件
     */
    private ApplicationContextRunner runner() throws IOException {
        String localYaml = new ClassPathResource("application-local.yml")
                .getContentAsString(StandardCharsets.UTF_8);
        assertTrue(localYaml.contains(PRIVATE_IMPORT));
        Path privateFile = directory.resolve("application-secret.yml");
        Path localFile = directory.resolve("application-local.yml");
        Files.writeString(localFile,
                localYaml.replace(PRIVATE_IMPORT, "optional:" + privateFile.toUri()),
                StandardCharsets.UTF_8);

        return new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=local",
                        "spring.config.location=" + localFile.toUri())
                .withInitializer(context -> {
                    // 只隔离本测试上下文，不修改操作系统环境变量或JVM系统属性
                    var sources = context.getEnvironment().getPropertySources();
                    sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withInitializer(new ConfigDataApplicationContextInitializer());
    }

    /**
     * 所有测试值均为虚构，JUnit会自动清理临时目录
     */
    private void prepareFakeCredentials() throws IOException {
        Files.writeString(directory.resolve("application-secret.yml"), """
                LOCALHUB_DB_USERNAME: 'local-test-user'
                LOCALHUB_DB_PASSWORD: 'test-only-password'
                """, StandardCharsets.UTF_8);
    }
}
