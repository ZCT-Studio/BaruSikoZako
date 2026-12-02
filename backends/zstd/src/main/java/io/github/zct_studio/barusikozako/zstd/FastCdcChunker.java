// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.zstd;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 基于 Gear 滚动哈希与归一化分块的 FastCDC 实现。
 *
 * <p>表值由固定种子经 SHA-256 确定性生成，保证跨平台、跨运行切分边界完全一致。
 */
final class FastCdcChunker {
    private static final long[] GEAR = buildGearTable();

    private final int minSize;
    private final int avgSize;
    private final int maxSize;
    private final long maskS;
    private final long maskL;

    @FunctionalInterface
    interface ChunkConsumer {
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    FastCdcChunker(int minSize, int avgSize, int maxSize) {
        if (minSize < ZstdMode.MIN_CHUNK_BYTES || maxSize > ZstdMode.MAX_CHUNK_BYTES ||
            minSize > avgSize || avgSize > maxSize)
            throw new IllegalArgumentException("Invalid FastCDC chunk size parameters");
        this.minSize = minSize;
        this.avgSize = avgSize;
        this.maxSize = maxSize;
        int bits = Math.max(1, 31 - Integer.numberOfLeadingZeros(avgSize));
        // 归一化切分：avgSize 之前使用更严的掩码 maskS，之后使用更宽的掩码 maskL
        this.maskS = mask(Math.min(62, bits + 1));
        this.maskL = mask(Math.max(1, bits - 1));
    }

    /** 将输入流按 FastCDC 切分并依次回调，总字节数必须严格等于 expectedSize */
    void chunk(InputStream input, long expectedSize, byte[] buffer, ChunkConsumer consumer) throws IOException {
        if (buffer.length < maxSize) throw new IllegalArgumentException("FastCDC buffer smaller than maxSize");
        long remaining = expectedSize;
        int filled = 0;
        while (remaining > 0 || filled > 0) {
            while (filled < maxSize && remaining > 0) {
                int want = (int) Math.min(maxSize - filled, remaining);
                int read = input.read(buffer, filled, want);
                if (read <= 0) throw new IOException(read == -1 ? "snapshot file shrank" : "snapshot stream made no progress");
                filled += read;
                remaining -= read;
            }
            if (filled == 0) break;
            int cut = findCutPoint(buffer, filled);
            consumer.accept(buffer, 0, cut);
            if (cut < filled) {
                System.arraycopy(buffer, cut, buffer, 0, filled - cut);
            }
            filled -= cut;
        }
        if (input.read() != -1) throw new IOException("snapshot file grew");
    }

    int findCutPoint(byte[] data, int length) {
        if (length <= minSize) return length;
        int limit = Math.min(length, maxSize);
        int normal = Math.min(avgSize, limit);
        long fp = 0L;
        int i = minSize;
        for (; i < normal; i++) {
            fp = (fp << 1) + GEAR[data[i] & 0xFF];
            if ((fp & maskS) == 0L) return i + 1;
        }
        for (; i < limit; i++) {
            fp = (fp << 1) + GEAR[data[i] & 0xFF];
            if ((fp & maskL) == 0L) return i + 1;
        }
        return limit;
    }

    private static long mask(int bits) {
        // 使用高位保留较早输入对 Gear 哈希的影响。保持掩码稳定以复用已有块。
        return -1L << (64 - bits);
    }

    private static long[] buildGearTable() {
        long[] table = new long[256];
        var digest = ZstdRepository.sha256();
        for (int i = 0; i < 256; i++) {
            digest.reset();
            digest.update(("BaruSikoZako-FastCDC-Gear-v1:" + i).getBytes(StandardCharsets.US_ASCII));
            byte[] hash = digest.digest();
            table[i] = ByteBuffer.wrap(hash, 0, 8).getLong();
        }
        return table;
    }
}
