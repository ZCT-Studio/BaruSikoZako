// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 ZCT Studio

package io.github.zct_studio.barusikozako.backend.internal;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

public final class VerifiedContent extends InputStream {
    private InputStream input;
    private final Runnable onVerified;
    private boolean started;
    private final byte[] expected;
    private final MessageDigest actual;
    private long remaining;
    private boolean verified;
    private boolean failed;

    public VerifiedContent(InputStream input, long length, byte[] expected, Runnable onVerified) {
        this.input = input;
        this.onVerified = onVerified;
        this.remaining = length;
        this.expected = expected.clone();
        try {
            actual = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    public void wrapReader(java.util.function.UnaryOperator<InputStream> wrap) {
        if (started) throw new IllegalStateException("Staged read already started");
        input = wrap.apply(input);
    }

    public String expectedSha256() {
        return HexFormat.of().formatHex(expected);
    }

    public String verifiedSha256() throws IOException {
        if (!verified || failed) throw new IOException("Staged content was not fully verified");
        return expectedSha256();
    }

    @Override
    public int read() throws IOException {
        if (failed) throw new IOException("Staged content verification already failed");
        if (verified) return -1;
        started = true;
        int value = input.read();
        if (value == -1) return end();
        if (remaining == 0) throw mismatch();
        remaining--;
        actual.update((byte) value);
        return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) return 0;
        if (failed) throw new IOException("Staged content verification already failed");
        if (verified) return -1;
        started = true;
        int count = input.read(bytes, offset, length);
        if (count == -1) return end();
        if (count > remaining) throw mismatch();
        remaining -= count;
        actual.update(bytes, offset, count);
        return count;
    }

    private int end() throws IOException {
        if (remaining != 0 || !MessageDigest.isEqual(expected, actual.digest())) throw mismatch();
        verified = true;
        onVerified.run();
        return -1;
    }

    private IOException mismatch() {
        failed = true;
        return new IOException("Staged copy differs from bytes read during capture");
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}