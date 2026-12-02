// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.standalone;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class ConfigChecks {
    private ConfigChecks() {}

    public static void main(String[] args) throws IOException {
        var root = Files.createTempDirectory("barusikozako-standalone-config-");
        try {
            emptyAndPartialServerLoadsDefaults(Files.createDirectory(root.resolve("empty")));
            migrateTwice(Files.createDirectory(root.resolve("roundtrip")));
            if (System.getProperty("os.name").startsWith("Windows"))
                readOnlyMigration(Files.createDirectory(root.resolve("locked")));
            invalidConfigurationSurvives(Files.createDirectory(root.resolve("invalid")));
        } finally {
            try (var files = Files.walk(root)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("Standalone configuration depth, migration round trip and rejection checks passed.");
    }

    private static void emptyAndPartialServerLoadsDefaults(Path root) throws IOException {
        Files.writeString(root.resolve("server.yml"), "# comment only\n");
        var emptyLoaded = StandaloneConfig.load(root);
        require(emptyLoaded.backendKeyword().equals(StandaloneConfig.DEFAULT_BACKEND), "empty server.yml lost default backend");
        StandaloneConfig.setServerValue(root, "ignore.gitignore", "true");
        require(StandaloneConfig.load(root).parseGitignore(), "partial server.yml setter did not persist");
    }

    private static void migrateTwice(Path root) throws IOException {
        StandaloneConfig.load(root);
        var server = root.resolve("server.yml");
        var original = quotedServer(server) + """
            extensions:
              boundary:
                nested:
                  scalar: 'value at the reader limit'
            extensions.boundary.nested.deep.dot.path.key: 'another value'
            """;
        Files.writeString(server, original);
        var backend = root.resolve(StandaloneConfig.DEFAULT_BACKEND + ".yml");
        Files.writeString(backend, """
            schema: "1"
            writeMode: "fixed-chunks-preview"
            maxFullBackups: "3"
            gcIntervalSeconds: "2h"
            """);

        var effective = StandaloneConfig.serverValues(root);
        var first = StandaloneConfig.load(root);
        var migratedServer = Files.readString(server);
        var migratedBackend = Files.readString(backend);
        require(!migratedServer.equals(original) && migratedBackend.contains("schema: 2"),
            "valid legacy configuration was not migrated");
        require(first.backendSettings().get("writeMode").equals("fixed-chunks")
                && first.backendSettings().get("dedup.fixed-chunks.maxFullBackups").equals("3")
                && first.backendSettings().get("gcIntervalSeconds").equals("2h"),
            "legacy backend semantics changed after migration");

        var second = StandaloneConfig.load(root);
        require(StandaloneConfig.serverValues(root).equals(effective), "flattened server settings did not round-trip");
        require(first.readLimits().equals(second.readLimits()) && first.backendSettings().equals(second.backendSettings()),
            "effective settings changed between consecutive loads");
        require(Files.readString(server).equals(migratedServer) && Files.readString(backend).equals(migratedBackend),
            "second load rewrote a migrated file");
    }

    private static void readOnlyMigration(Path root) throws IOException {
        StandaloneConfig.load(root);
        var server = root.resolve("server.yml");
        var backend = root.resolve(StandaloneConfig.DEFAULT_BACKEND + ".yml");
        Files.writeString(server, quotedServer(server));
        var legacy = "schema: \"1\"\nwriteMode: \"fixed-chunks-preview\"\n";
        Files.writeString(backend, legacy);
        Files.setAttribute(backend, "dos:readonly", true);
        try {
            var loaded = StandaloneConfig.load(root);
            require(loaded.backendSettings().get("writeMode").equals("fixed-chunks"), "lost validated in-memory settings");
            require(Files.readString(backend).equals(legacy) && Files.readString(server).contains("schema: 1"),
                "per-file persistence damaged the read-only source or lost the successful migration");
            try {
                StandaloneConfig.setBackendValue(root, "level", "7");
                throw new AssertionError("explicit setter reported success on read-only target");
            } catch (IOException expected) {
                require(Files.readString(backend).equals(legacy), "failed setter changed the target");
            }
            try (var leftovers = Files.newDirectoryStream(root, ".config-*")) {
                require(!leftovers.iterator().hasNext(), "failed replacement left a staged file");
            }
        } finally {
            Files.setAttribute(backend, "dos:readonly", false);
        }
        StandaloneConfig.load(root);
        require(Files.readString(backend).contains("schema: 2"), "next load did not finish the migration");
    }

    private static void invalidConfigurationSurvives(Path root) throws IOException {
        StandaloneConfig.load(root);
        var server = root.resolve("server.yml");
        var valid = quotedServer(server);
        var badDepth = valid + """
            extensions:
              a:
                b:
                  c:
                    d:
                      e: too deep
            """;
        assertServerRejected(root, server, badDepth);
        assertServerRejected(root, server, valid.replace("schema: \"1\"", "schema: \"99\""));
        assertServerRejected(root, server, valid.replace("contentBytes: 256GiB", "contentBytes: invalid"));
        assertServerRejected(root, server, valid + "\nverify: invalid\n");

        Files.writeString(server, valid);
        var backend = root.resolve(StandaloneConfig.DEFAULT_BACKEND + ".yml");
        var invalidBackend = "schema: \"1\"\nmaxIncrementals: \"-1\"\n";
        Files.writeString(backend, invalidBackend);
        expectFailure(root);
        require(Files.readString(server).equals(valid) && Files.readString(backend).equals(invalidBackend),
            "validation failure changed a legacy configuration");
    }

    private static void assertServerRejected(Path root, Path file, String original) throws IOException {
        Files.writeString(file, original);
        expectFailure(root);
        require(Files.readString(file).equals(original), "migration overwrote an invalid server configuration");
    }

    private static String quotedServer(Path file) throws IOException {
        return Files.readString(file).replace("schema: 1", "schema: \"1\"");
    }

    private static void expectFailure(Path root) {
        try {
            StandaloneConfig.load(root);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("configuration unexpectedly accepted");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
