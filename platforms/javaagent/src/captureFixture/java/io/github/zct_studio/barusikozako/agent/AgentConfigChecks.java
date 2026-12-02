// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public final class AgentConfigChecks {
    public static void main(String[] args) throws IOException {
        var root = Files.createTempDirectory("barusikozako-agent-config-");
        var file = root.resolve("backend.yml");
        try {
            var defaults = Map.of("schema", "1", "a.b.c.d.e.f", "0123");
            Files.writeString(file, "schema: \"1\"\na.b.c.d.e.f: '0123'\n");
            var original = Files.readString(file);
            var first = load(file, defaults);
            var migrated = Files.readString(file);
            if (original.equals(migrated) || !first.equals(defaults) || !load(file, defaults).equals(first)
                || !Files.readString(file).equals(migrated)) throw new AssertionError("Agent migration did not round-trip");
            for (var invalid : List.of("a: {b: {c: {d: {e: deep}}}}", "a: one\na.b: two",
                    "a.b.c.d: x\na.b.c.d.e: y", "a..b: x", "a.b: 1\na: {b: 2}", "a: 1\na: 2",
                    "a: 1.5", "a: 99999999999999999999999", "a: 2026-12-02", "a: null",
                    "a: [item]", "a: {}", "a: " + "x".repeat(65536))) {
                Files.writeString(file, "schema: \"1\"\n" + invalid);
                var before = Files.readString(file);
                // A permissive provider must never see input which violates the YAML boundary.
                try {
                    AgentBackendConfig.loadFile(file, defaults, raw -> {
                        throw new AssertionError("invalid YAML reached the migrator");
                    }, Function.identity());
                    throw new AssertionError("accepted invalid configuration");
                } catch (IOException expected) {
                    if (!Files.readString(file).equals(before)) throw new AssertionError("invalid file was changed");
                }
            }
            Files.writeString(file, original);
            try {
                load(file, Map.of("schema", "1", "a.b.c.d.e.f", "", "large", "界".repeat(24000)));
                throw new AssertionError("oversized serialized output was written");
            } catch (IOException expected) {
                if (!Files.readString(file).equals(original)) throw new AssertionError("oversized migration replaced source");
            }
        } finally {
            try (var files = Files.list(root)) {
                for (var path : files.toList()) Files.delete(path);
            }
            Files.delete(root);
        }
        System.out.println("Agent YAML boundaries, repeated migration and invalid write-back checks passed.");
    }

    private static Map<String, String> load(Path file, Map<String, String> defaults) throws IOException {
        return AgentBackendConfig.loadFile(file, defaults, Function.identity(), Function.identity());
    }
}
