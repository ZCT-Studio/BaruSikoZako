// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 独立验证 api.yml 的创建、解析与从 server.yml 的迁移，不依赖游戏或加载器。
 *
 * <pre>
 * javac -encoding UTF-8 -d /tmp/config-check -cp &lt;编译产物&gt; \
 *   platforms/minecraft/tools/ConfigMigrationCheck.java
 * java -cp /tmp/config-check:&lt;编译产物&gt; io.github.zct_studio.barusikozako.ConfigMigrationCheck
 * </pre>
 */
public final class ConfigMigrationCheck {
    private static int failures;
    private static volatile Path configDirectory;
    private static Path fixtureRoot;

    public static void main(String[] args) throws Exception {
        LoaderBridge.install(new LoaderBridge.Binding() {
            @Override public Path configDirectory() { return configDirectory; }
            @Override public String productVersion() { return "test"; }
            @Override public boolean apiAvailable() { return true; }
            @Override public <T> List<LoaderBridge.Entry<T>> entries(String channel, Class<T> contract) {
                return List.of();
            }
        });

        fixtureRoot = Files.createTempDirectory("barusikozako-config-check-");
        try {
            legacyServerConfigIsMigrated();
            freshInstallKeepsAuthorizationDisabled();
            unknownKeyIsRejected();
            invalidEnabledValueIsRejected();
            ambiguousScalarsRoundTripSafely();
            progressSchemaThreeKeepsSettings();
        } finally {
            try (var paths = Files.walk(fixtureRoot)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }

        if (failures > 0) {
            System.out.println(failures + " 项失败");
            System.exit(1);
        }
        System.out.println("全部检查通过");
    }

    private static void legacyServerConfigIsMigrated() throws Exception {
        var root = Files.createTempDirectory(fixtureRoot, "cfg-legacy");
        configDirectory = root;
        var directory = root.resolve("barusikozako");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("server.yml"), """
            schema: "1"
            backend: "barusikozako_backendzstd"
            api:
              integrations: "zakobakui"
              maintenanceIntegrations: "zakobakui"
            """, StandardCharsets.UTF_8);

        var offline = ApiConfig.load(false);
        check("首次离线读取沿用旧授权名单", offline.authorization() && offline.integrations().contains("zakobakui")
            && !Files.exists(directory.resolve("api.yml")));
        var config = ServerConfig.load(true);
        check("旧 server.yml 仍可解析", config != null);
        var apiFile = directory.resolve("api.yml");
        check("迁移后生成 api.yml", Files.isRegularFile(apiFile));
        var text = Files.readString(apiFile, StandardCharsets.UTF_8);
        check("迁移后开启授权", text.contains("enabled: true"));
        check("迁移保留 integrations", text.contains("integrations: zakobakui"));

        var api = ApiConfig.load(false);
        check("授权开启", api.authorization());
        check("名单包含 zakobakui", api.integrations().contains("zakobakui"));
        check("维护名单包含 zakobakui", api.maintenanceIntegrations().contains("zakobakui"));

        YamlSettings.change(directory.resolve("server.yml"), ServerConfig.defaults(),
            "schedule.intervalSeconds", "60", ServerConfig::parse, ServerConfig::stripLegacyAuthorization);
        check("旧 server.yml 迁移后可正常修改配置项", ServerConfig.load(false).backupIntervalSeconds() == 60);
    }

    private static void freshInstallKeepsAuthorizationDisabled() throws Exception {
        var root = Files.createTempDirectory(fixtureRoot, "cfg-fresh");
        configDirectory = root;
        var directory = root.resolve("barusikozako");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("server.yml"),
            "schema: \"1\"\nbackend: \"barusikozako_backendzstd\"\n", StandardCharsets.UTF_8);

        ServerConfig.load(true);
        var api = ApiConfig.load(true);
        check("全新安装默认关闭授权", !api.authorization());
        check("全新安装名单为空", api.integrations().isEmpty() && api.maintenanceIntegrations().isEmpty());
        var text = Files.readString(directory.resolve("api.yml"), StandardCharsets.UTF_8);
        check("api.yml 带 schema", text.contains("schema: 1"));
        check("api.yml 带双语注释", text.contains("高级功能") && text.contains("advanced"));
    }

    private static void unknownKeyIsRejected() throws Exception {
        var root = Files.createTempDirectory(fixtureRoot, "cfg-unknown");
        configDirectory = root;
        var directory = Files.createDirectories(root.resolve("barusikozako"));
        var invalidContent = """
            schema: "1"
            authorization:
              enabled: "false"
              mystery: "x"
            """;
        var apiFile = directory.resolve("api.yml");
        Files.writeString(apiFile, invalidContent, StandardCharsets.UTF_8);
        boolean rejected = false;
        try {
            ApiConfig.load(true);
        } catch (IOException expected) {
            rejected = true;
        }
        check("未知键被拒绝", rejected);
        check("校验失败时不改写旧版引号文件", invalidContent.equals(Files.readString(apiFile, StandardCharsets.UTF_8)));
    }

    private static void invalidEnabledValueIsRejected() throws Exception {
        var root = Files.createTempDirectory(fixtureRoot, "cfg-invalid");
        configDirectory = root;
        var directory = Files.createDirectories(root.resolve("barusikozako"));
        Files.writeString(directory.resolve("api.yml"), """
            schema: "1"
            authorization:
              enabled: "maybe"
            """, StandardCharsets.UTF_8);
        boolean rejected = false;
        try {
            ApiConfig.load(false);
        } catch (IOException expected) {
            rejected = true;
        }
        check("非法开关值被拒绝", rejected);
        var denied = ApiConfig.loadForIntegrations();
        check("无效授权配置拒绝全部外部集成与生命周期回调", denied.authorization()
            && denied.integrations().isEmpty() && denied.maintenanceIntegrations().isEmpty()
            && denied.lifecycleAllowlist().orElseThrow().isEmpty());
    }

    private static void ambiguousScalarsRoundTripSafely() throws Exception {
        var root = Files.createTempDirectory(fixtureRoot, "cfg-scalars");
        var file = root.resolve("scalars.yml");
        var expected = new java.util.LinkedHashMap<String, String>();
        expected.put("schema", "1");
        expected.put("octalLike", "0123");
        expected.put("hexLike", "0x10");
        expected.put("underscoreInt", "1_000");
        expected.put("sciFloat", "1e5");
        expected.put("isoDate", "2026-12-02");
        expected.put("unitValue", "256KB");
        expected.put("flag", "true");
        expected.put("zero", "0");
        YamlSettings.writeAtomically(file, expected, "");
        var loaded = YamlSettings.load(file, expected, false, java.util.Map::of);
        check("歧义标量写回再解析完全等价", expected.equals(loaded));
    }

    private static void progressSchemaThreeKeepsSettings() throws IOException {
        var directory = Files.createTempDirectory(fixtureRoot, "progress-");
        var file = directory.resolve(ProgressConfig.FILE);
        var original = """
            # 保留这行注释
            schema: 3
            update-interval: 500ms
            template:
              backup:
                bossbar: 'Custom {percent}'
            backup:
              non-initiated:
                audience: all
              bossbar:
                text-color: '#123456'
              progress:
                show-speed: false
            """;
        Files.writeString(file, original);
        var config = ProgressConfig.load(directory);
        check("旧进度配置保留刷新间隔", config.updateIntervalMillis() == 500);
        check("旧进度配置保留受众、颜色和开关", config.backup().nonInitiated().audience() == ProgressConfig.Audience.ALL
            && config.backup().bossbar().textColor().equals("#123456") && !config.backup().info().speed());
        check("旧进度配置保留自定义模板", config.backup().templates().bossbar().equals("Custom {percent}"));
        check("旧进度配置文件和注释保持原样", Files.readString(file).equals(original));
    }

    private static void check(String name, boolean condition) {
        if (condition) {
            System.out.println("PASS " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name);
        }
    }
}
