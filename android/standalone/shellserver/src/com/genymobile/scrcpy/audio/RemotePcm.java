package com.genymobile.scrcpy.audio;

import java.nio.ByteBuffer;

/** SE Record keeps the remote (right) PCM16 samples at their original gain. */
public final class RemotePcm {
    private RemotePcm() {}
    public static int compact(ByteBuffer data, int offset, int size) {
        if (size < 0 || size % 4 != 0 || offset < 0 || offset > data.limit() - size) {
            throw new IllegalArgumentException("Invalid stereo PCM16 span");
        }
        for (int i = 0; i < size / 4; i++) {
            data.putShort(offset + i * 2, data.getShort(offset + i * 4 + 2));
        }
        return size / 2;
    }
}
