// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako;

import io.github.zct_studio.barusikozako.platform.windows.WindowsDirectorySync;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

final class RecoveryPoints {
    private static final Pattern NAME = Pattern.compile("[0-9TZ.\\-]+-(rollback|recovery)-[0-9a-f-]{36}");
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    record Point(Path path, UUID id, boolean currentWorld) {
        java.time.Instant createdAt() {
            var name = path.getFileName().toString();
            var timestamp = name.substring(0, name.lastIndexOf(name.contains("-rollback-") ? "-rollback-" : "-recovery-"));
            return java.time.Instant.parse(timestamp.substring(0, 11) + timestamp.substring(11).replace('-', ':'));
        }

        Path pin() { return path.resolve("queued"); }
        Path original() { return path.resolve("original"); }
    }

    static Path root() {
        return LoaderBridge.configDirectory().toAbsolutePath().normalize().getParent()
            .resolve("barusikozako").resolve("recovery");
    }

    static Path directory(Path path, boolean create) throws IOException {
        if (create) Files.createDirectories(path);
        if (!Files.isDirectory(path, NOFOLLOW) || !path.toRealPath().equals(path))
            throw new IOException("Invalid recovery directory: " + path);
        return path;
    }

    static Point point(Path world, String selector, boolean other) throws IOException {
        return point(world, selector, other, false);
    }

    private static Point point(Path world, String selector, boolean other, boolean allowDeleted) throws IOException {
        var fields = selector.split(":", -1);
        if (fields.length != (other ? 2 : 1)) throw new IOException("Invalid recovery selector");
        var group = other ? fields[0] : world.getFileName().toString();
        var name = fields[fields.length - 1];
        if (group.isBlank() || group.equals(".") || group.equals("..") || group.matches(".*[/\\\\:\\p{Cntrl}].*")
            || !NAME.matcher(name).matches()) throw new IOException("Invalid recovery selector");
        var id = FabricOperations.parseId(name.substring(name.length() - 36));
        var path = root().resolve(group).resolve(name);
        boolean deleted = allowDeleted && Files.notExists(path, NOFOLLOW);
        if (deleted) path = deletedPath(path);
        directory(path, false);
        if (!deleted) directory(path.resolve("original"), false);
        var intent = record(path.resolve("intent"));
        var fieldsOnDisk = intent.split("\n");
        if (fieldsOnDisk.length != 6 || !fieldsOnDisk[0].equals("barusikozako-restore/1")
            || !fieldsOnDisk[2].equals(id.toString()) || !fieldsOnDisk[4].equals(name)
            || !record(path.resolve("committed")).equals(id.toString()))
            throw new IOException("Recovery point is not a committed archive");
        boolean current = fieldsOnDisk[5].equals(worldIdentity(world));
        if (!other && !current) throw new IOException("Recovery point belongs to another world");
        return new Point(path, id, current);
    }

    private static String worldIdentity(Path world) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(world.toString()
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String record(Path file) throws IOException {
        try (var input = Files.newInputStream(file, NOFOLLOW)) {
            var bytes = input.readNBytes(512);
            if (bytes.length == 512) throw new IOException("Recovery record is too large");
            return new String(bytes, java.nio.charset.StandardCharsets.US_ASCII).stripTrailing();
        }
    }

    static boolean reservedFor(Point point, UUID operation) throws IOException {
        return Files.isRegularFile(point.pin(), NOFOLLOW) && record(point.pin()).equals(operation.toString());
    }

    static List<String> suggestions(Path world, boolean other, String prefix) throws IOException {
        var root = root();
        if (Files.notExists(root, NOFOLLOW)) return List.of();
        directory(root, false);
        var values = new ArrayList<String>();
        try (var groups = Files.newDirectoryStream(root, path -> Files.isDirectory(path, NOFOLLOW))) {
            for (var group : groups) {
                if (!other && !group.getFileName().equals(world.getFileName())) continue;
                var qualified = other ? group.getFileName() + ":" : "";
                if (other && !(qualified.startsWith(prefix) || prefix.startsWith(qualified))) continue;
                try (var points = Files.newDirectoryStream(group, path -> NAME.matcher(path.getFileName().toString()).matches())) {
                    for (var path : points) {
                        var selector = qualified + path.getFileName();
                        if (selector.startsWith(prefix)) {
                            try { point(world, selector, other); values.add(selector); }
                            catch (IOException | IllegalArgumentException unavailable) { continue; }
                        }
                        if (values.size() == 100) return values;
                    }
                }
            }
        }
        return values;
    }

    interface Operation<T> { T run() throws IOException; }

    static <T> T locked(Operation<T> operation) throws IOException {
        var root = directory(root(), true);
        try (var file = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, NOFOLLOW); var lock = file.tryLock()) {
            if (lock == null) throw new IOException("Recovery directory is busy");
            return operation.run();
        } catch (java.nio.channels.OverlappingFileLockException busy) {
            throw new IOException("Recovery directory is busy", busy);
        }
    }

    private static Path deletedPath(Path path) {
        return path.resolveSibling(".deleted-" + path.getFileName());
    }

    static void clean(Path world, String selector, boolean other) throws IOException {
        var point = point(world, selector, other, true);
        if (!Files.notExists(point.pin(), NOFOLLOW)) throw new IOException("Recovery point is queued");
        var trash = point.path().getFileName().toString().startsWith(".deleted-")
            ? point.path() : deletedPath(point.path());
        if (!trash.equals(point.path())) {
            if (!Files.notExists(trash, NOFOLLOW)) throw new IOException("Recovery deletion record already exists");
            Files.move(point.path(), trash, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
        ServerRepository.forceDirectory(trash.getParent());
        var original = trash.resolve("original");
        if (Files.notExists(original, NOFOLLOW)) {
            ServerRepository.forceDirectory(trash);
            return;
        }
        directory(original, false);
        boolean windows = trash.getFileSystem().getSeparator().equals("\\");
        var windowsVolume = windows ? WindowsDirectorySync.volume(trash) : null;
        var fileStore = windows ? null : Files.getFileStore(trash);
        Files.walkFileTree(original, new java.nio.file.SimpleFileVisitor<Path>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                directory(dir, false);
                boolean sameVolume = windows ? windowsVolume.equalsIgnoreCase(WindowsDirectorySync.volume(dir))
                    : fileStore.equals(Files.getFileStore(dir));
                if (!sameVolume)
                    throw new IOException("Recovery cleanup crossed a filesystem boundary");
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        ServerRepository.forceDirectory(trash);
    }
}
