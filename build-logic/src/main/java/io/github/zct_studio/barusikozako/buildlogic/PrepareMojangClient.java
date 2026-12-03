// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.buildlogic;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.regex.Pattern;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/** 下载并缓存指定版本 Mojang 官方客户端 jar 与映射文件，供 FML 编译单人客户端 GUI。 */
@DisableCachingByDefault(because = "Downloads and caches official Mojang client artifacts locally")
public abstract class PrepareMojangClient extends DefaultTask {
    private static final String MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    @Input public abstract Property<String> getMinecraftVersion();
    @Input public abstract Property<Boolean> getNeedsMappings();
    @Internal public abstract Property<Boolean> getOffline();
    @Internal public abstract DirectoryProperty getCacheDirectory();
    @OutputFile public abstract RegularFileProperty getClientJar();
    @Optional @OutputFile public abstract RegularFileProperty getClientMappings();

    @TaskAction
    public void prepare() throws IOException {
        var dir = getCacheDirectory().get().getAsFile().toPath();
        Files.createDirectories(dir);
        var clientJar = getClientJar().get().getAsFile().toPath();
        boolean needsMappings = getNeedsMappings().get();
        Path mappingsFile = needsMappings ? getClientMappings().get().getAsFile().toPath() : null;

        if (Files.isRegularFile(clientJar) && (!needsMappings || Files.isRegularFile(mappingsFile))) {
            return;
        }
        if (getOffline().get()) {
            throw new GradleException("Mojang client compile input missing in offline mode: " + clientJar);
        }

        var lockPath = dir.resolve("client.lock");
        try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            if (Files.isRegularFile(clientJar) && (!needsMappings || Files.isRegularFile(mappingsFile))) {
                return;
            }
            String version = getMinecraftVersion().get();
            String manifest = fetchText(MANIFEST_URL);
            String versionUrl = extractVersionUrl(manifest, version);
            if (versionUrl == null) {
                throw new GradleException("Could not locate Minecraft " + version + " in Mojang version manifest");
            }
            String versionMeta = fetchText(versionUrl);
            if (!Files.isRegularFile(clientJar)) {
                String clientUrl = extractDownloadUrl(versionMeta, "client");
                if (clientUrl == null) {
                    throw new GradleException("Could not locate client download URL for Minecraft " + version);
                }
                downloadFile(clientUrl, clientJar);
            }
            if (needsMappings && !Files.isRegularFile(mappingsFile)) {
                String mappingsUrl = extractDownloadUrl(versionMeta, "client_mappings");
                if (mappingsUrl == null) {
                    throw new GradleException("Could not locate client_mappings URL for Minecraft " + version);
                }
                downloadFile(mappingsUrl, mappingsFile);
            }
        }
    }

    private static String extractVersionUrl(String manifest, String version) {
        var pattern = Pattern.compile("\"id\"\\s*:\\s*\"" + Pattern.quote(version) + "\"[^{}]*?\"url\"\\s*:\\s*\"([^\"]+)\"");
        var matcher = pattern.matcher(manifest);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String extractDownloadUrl(String meta, String key) {
        var pattern = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\{[^{}]*?\"url\"\\s*:\\s*\"([^\"]+)\"");
        var matcher = pattern.matcher(meta);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String fetchText(String url) throws IOException {
        var conn = URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(60_000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (BaruSikoZako Gradle build)");
        try (var stream = conn.getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void downloadFile(String url, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        var staging = Files.createTempFile(target.getParent(), "mojang-", ".tmp");
        try {
            var conn = URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(120_000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (BaruSikoZako Gradle build)");
            try (var stream = conn.getInputStream()) {
                Files.copy(stream, staging, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
