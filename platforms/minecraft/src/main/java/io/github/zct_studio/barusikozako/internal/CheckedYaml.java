// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.internal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/** Internal flat-key YAML codec shared by the three platform entry points. */
public final class CheckedYaml {
    private static final int MAX_BYTES = 64 * 1024;
    private static final int MAX_DEPTH = 4;

    private CheckedYaml() {}

    public static boolean legacyQuoted(String text) {
        return text.lines().anyMatch(line -> line.strip().matches("schema:\\s*\"[0-9]+\""));
    }

    public static byte[] encode(Map<String, String> values, String header, Map<String, String> descriptions)
            throws IOException {
        var root = expand(values);
        var options = new org.yaml.snakeyaml.DumperOptions();
        options.setDefaultScalarStyle(org.yaml.snakeyaml.DumperOptions.ScalarStyle.DOUBLE_QUOTED);
        options.setSplitLines(false);
        var output = new StringBuilder(header);
        render(output, root, new Yaml(options), safeLoader(), descriptions, "", 0);
        if (values.isEmpty()) output.append("{}\n");
        var bytes = output.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("Configuration exceeds 64 KiB");
        if (!parse(output.toString()).equals(values)) throw new IOException("Configuration changes meaning after serialization");
        return bytes;
    }

    private static final class Node {
        final Map<String, Node> children = new LinkedHashMap<>();
        String value;
    }

    private static Node expand(Map<String, String> values) throws IOException {
        var paths = new java.util.TreeSet<String>();
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            if (key == null || key.isEmpty() || key.startsWith(".") || key.endsWith(".") || key.contains("..")
                    || entry.getValue() == null) throw new IOException("Invalid configuration path: " + key);
            paths.add(key);
        }
        var root = new Node();
        // Keep schema first and cap the rendered tree depth even for a long dotted legacy key.
        if (paths.contains("schema")) root.children.put("schema", new Node());
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            String childPrefix = key + ".";
            String child = paths.ceiling(childPrefix);
            if (child != null && child.startsWith(childPrefix)) throw new IOException("Conflicting configuration path: " + key);
            var node = root;
            for (var part : key.split("\\.", MAX_DEPTH)) {
                node = node.children.computeIfAbsent(part, ignored -> new Node());
            }
            node.value = entry.getValue();
        }
        return root;
    }

    private static void render(StringBuilder output, Node parent, Yaml yaml, Yaml loader,
                               Map<String, String> descriptions, String prefix, int depth) throws IOException {
        var indent = "  ".repeat(depth);
        for (var entry : parent.children.entrySet()) {
            var key = entry.getKey();
            var node = entry.getValue();
            var path = prefix.isEmpty() ? key : prefix + "." + key;
            appendDescription(output, path, indent, descriptions);
            if (node.value == null) {
                output.append(indent).append(scalarKey(yaml, key)).append(":\n");
                render(output, node, yaml, loader, descriptions, path, depth + 1);
            } else {
                appendValue(output, yaml, loader, key, node.value, indent);
            }
            if (output.length() > MAX_BYTES) throw new IOException("Configuration exceeds 64 KiB");
        }
    }

    private static Yaml safeLoader() {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(MAX_DEPTH);
        options.setCodePointLimit(MAX_BYTES);
        return new Yaml(new SafeConstructor(options));
    }

    private static String scalarKey(Yaml yaml, String key) {
        if (key.matches("[A-Za-z_][A-Za-z0-9_.-]*") && !key.matches("(?i)true|false|yes|no|on|off|null|y|n")) return key;
        return yaml.dump(key).stripTrailing();
    }

    private static void appendDescription(StringBuilder output, String path, String indent, Map<String, String> descriptions) {
        var description = descriptions.get(path);
        if (description != null) description.lines().forEach(line -> output.append(indent).append("# ").append(line).append('\n'));
    }

    private static void appendValue(StringBuilder output, Yaml yaml, Yaml loader,
                                    String key, String value, String indent) {
        output.append(indent).append(scalarKey(yaml, key)).append(": ")
                .append(formatNativeScalar(yaml, loader, value)).append("\n\n");
    }

    private static String formatNativeScalar(Yaml yaml, Yaml loader, String value) {
        if ("true".equals(value) || "false".equals(value)) return value;
        if (value.matches("0|-?[1-9][0-9]*")) {
            try {
                Long.parseLong(value);
                return value;
            } catch (NumberFormatException ignored) {
                // 超出 64 位整数则保留字符串引号
            }
        }
        if (value.matches("[A-Za-z0-9][A-Za-z0-9_./-]*")
                && !value.matches("(?i)true|false|yes|no|on|off|null|y|n|~|\\.inf|-\\.inf|\\.nan")
                && !value.matches("[+-]?[0-9]+\\.[0-9]+")) {
            try {
                Object parsed = loader.load(value);
                if (parsed instanceof String && value.equals(parsed)) {
                    return value;
                }
            } catch (YAMLException ignored) {
                // 解析存在歧义时退回双引号字符串
            }
        }
        return yaml.dump(value).stripTrailing();
    }

    // A legacy authorization migration may create api.yml. Publish its complete contents
    // without replacing a config that another process created in the meantime.
    public static void createMigrated(Path file, byte[] content) throws IOException {
        try {
            writeStaged(file, content, null, true);
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Atomic no-replace creation is unsupported: " + file, unsupported);
        }
    }

    public static void replace(Path file, byte[] content, String expected) throws IOException {
        try {
            writeStaged(file, content, expected, false);
        } catch (UnsupportedOperationException unsupported) {
            // Includes ReadOnlyFileSystemException from providers that cannot stage or rename files.
            throw new IOException("Cannot atomically replace configuration on this filesystem: " + file, unsupported);
        }
    }

    private static void writeStaged(Path file, byte[] content, String expected, boolean create) throws IOException {
        var staged = Files.createTempFile(file.getParent(), ".config-", ".yml");
        try (var cleanup = (java.io.Closeable) () -> Files.deleteIfExists(staged)) {
            try (var channel = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            if (create) {
                Files.createLink(file, staged);
                return;
            }
            if (expected != null && !expected.equals(readText(file)))
                throw new IOException("Configuration changed before replacement: " + file);
            try {
                Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("Atomic configuration replacement is unsupported: " + file, unsupported);
            }
        }
    }

    /** Only optional migration write-back may use an unchanged, validated source after an I/O failure. */
    public static void persistMigration(Path file, byte[] content, String original) throws IOException {
        try {
            replace(file, content, original);
        } catch (IOException failure) {
            final String current;
            try {
                current = readText(file);
            } catch (IOException check) {
                failure.addSuppressed(check);
                throw failure;
            }
            if (!original.equals(current)) throw failure;
            System.getLogger("BaruSikoZako").log(System.Logger.Level.WARNING,
                "Could not persist configuration migration for " + file + "; using validated settings in memory", failure);
        }
    }

    public static String readText(Path file) throws IOException {
        var info = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isRegularFile()) throw new IOException("Expected a regular configuration file: " + file);
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var content = stream.readNBytes(MAX_BYTES + 1);
            if (content.length > MAX_BYTES) throw new IOException("Configuration exceeds 64 KiB");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        }
    }

    public static Map<String, String> parse(String text) throws IOException {
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
            throw new IOException("Configuration exceeds 64 KiB");
        try {
            Object loaded = safeLoader().load(text);
            if (!(loaded instanceof Map<?, ?> fields)) throw new IOException("Expected a YAML configuration mapping");
            var values = new LinkedHashMap<String, String>();
            flatten(fields, "", values);
            expand(values);
            return values;
        } catch (YAMLException invalid) {
            throw new IOException("Invalid YAML configuration", invalid);
        }
    }

    private static void flatten(Map<?, ?> fields, String prefix, Map<String, String> values) throws IOException {
        for (var field : fields.entrySet()) {
            if (!(field.getKey() instanceof String key) || key.isEmpty())
                throw new IOException("Expected non-empty string configuration keys");
            var path = prefix.isEmpty() ? key : prefix + "." + key;
            var value = field.getValue();
            if (value instanceof Map<?, ?> nested) {
                if (nested.isEmpty()) throw new IOException("Empty configuration mapping: " + path);
                flatten(nested, path, values);
            } else {
                if (!(value instanceof String || value instanceof Integer || value instanceof Long || value instanceof Boolean))
                    throw new IOException("Expected scalar YAML configuration value: " + path);
                if (values.putIfAbsent(path, value.toString()) != null)
                    throw new IOException("Duplicate configuration key: " + path);
            }
        }
    }
}
