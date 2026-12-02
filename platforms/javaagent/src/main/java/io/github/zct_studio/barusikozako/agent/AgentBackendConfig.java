// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.agent;

import io.github.zct_studio.barusikozako.internal.CheckedYaml;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

final class AgentBackendConfig {
    private static final String HEADER =
        "# Time units: ms, s, m, h, d, w, M/month (30 days), y (365 days) / 时间单位：ms、s、m、h、d、w、M/month（30 天）、y（365 天）\n"
        + "# Size units: B/Byte, KB, MB, GB, TB (decimal); KiB, MiB, GiB, TiB (binary)\n\n";

    private AgentBackendConfig() {}

    static synchronized <T> T load(String keyword, Map<String, String> defaults,
                                   Function<Map<String, String>, Map<String, String>> migrator,
                                   Function<Map<String, String>, T> configure) throws IOException {
        if (!keyword.matches("[a-z][a-z0-9_-]{1,63}"))
            throw new IOException("Invalid backend keyword");
        Path file = Path.of(".").toRealPath().resolve("config/barusikozako").resolve(keyword + ".yml");
        return loadFile(file, defaults, migrator, configure);
    }

    static <T> T loadFile(Path file, Map<String, String> defaults,
                          Function<Map<String, String>, Map<String, String>> migrator,
                          Function<Map<String, String>, T> configure) throws IOException {
        String text;
        try {
            text = CheckedYaml.readText(file);
        } catch (NoSuchFileException absent) {
            Files.createDirectories(file.getParent());
            var encoded = CheckedYaml.encode(defaults, HEADER, Map.of());
            try {
                Files.write(file, encoded, StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException concurrent) {
                // Read the configuration that won creation.
            }
            text = CheckedYaml.readText(file);
        }
        var raw = CheckedYaml.parse(text);
        try {
            var migrated = migrator.apply(raw);
            var values = new LinkedHashMap<>(defaults);
            for (var entry : migrated.entrySet()) {
                if (!defaults.containsKey(entry.getKey()))
                    throw new IOException("Unknown backend configuration key: " + entry.getKey());
                values.put(entry.getKey(), entry.getValue());
            }
            var settings = configure.apply(Map.copyOf(values));
            if (!migrated.equals(raw) || CheckedYaml.legacyQuoted(text))
                CheckedYaml.persistMigration(file, CheckedYaml.encode(values, HEADER, Map.of()), text);
            return settings;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid backend configuration in " + file + ": " + invalid.getMessage(), invalid);
        }
    }
}
