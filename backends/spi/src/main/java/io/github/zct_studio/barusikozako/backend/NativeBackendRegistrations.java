// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.backend;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** 内嵌后端与加载器入口共享的注册表 */
public final class NativeBackendRegistrations {
    private static final List<Entry> ENTRIES = new CopyOnWriteArrayList<>();

    private NativeBackendRegistrations() {}

    public record Entry(BackendProvider provider, String version) {}

    public static void register(BackendProvider provider, String version) {
        ENTRIES.add(new Entry(Objects.requireNonNull(provider), version));
    }

    public static List<Entry> entries() {
        return List.copyOf(ENTRIES);
    }
}
