package io.aawireless.wirelessaamanipulator.hud;

import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_FIRST;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_LAST;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_MIDDLE;

import java.io.ByteArrayOutputStream;

/**
 * Pure per-channel Android Auto fragment reassembler for tapping large H.264 video messages
 * ({@code MEDIA_MESSAGE_CODEC_CONFIG} and {@code MEDIA_MESSAGE_DATA}) that Gearhead splits
 * across {@code FLAG_FIRST} / {@code FLAG_MIDDLE} / {@code FLAG_LAST} frames.
 */
public final class AaVideoReassembler {

    public static final int MAX_REASSEMBLED_BYTES = 2 * 1024 * 1024;

    public static final class CompleteMessage {
        public final int messageId;
        public final byte[] payload;

        public CompleteMessage(int messageId, byte[] payload) {
            this.messageId = messageId;
            this.payload = payload;
        }
    }

    private boolean active = false;
    private int activeMsgId = -1;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);

    public synchronized void reset() {
        active = false;
        activeMsgId = -1;
        buffer.reset();
    }

    /**
     * Feeds one decrypted AA frame's flag, messageId, and data bytes.
     *
     * @return a complete message when {@code FLAG_ALL} or {@code FLAG_LAST} completes one,
     *         otherwise {@code null}.
     */
    public synchronized CompleteMessage feed(byte flag, int messageId, byte[] data) {
        if (data == null) return null;
        if (flag == FLAG_ALL) {
            reset();
            if (data.length > MAX_REASSEMBLED_BYTES) return null;
            return new CompleteMessage(messageId, data.clone());
        }
        if (flag == FLAG_FIRST) {
            reset();
            if (data.length > MAX_REASSEMBLED_BYTES) return null;
            active = true;
            activeMsgId = messageId;
            buffer.write(data, 0, data.length);
            return null;
        }
        if (!active) {
            return null;
        }
        if (buffer.size() + data.length > MAX_REASSEMBLED_BYTES) {
            reset();
            return null;
        }
        if (flag == FLAG_MIDDLE) {
            buffer.write(data, 0, data.length);
            return null;
        }
        if (flag == FLAG_LAST) {
            buffer.write(data, 0, data.length);
            CompleteMessage done = new CompleteMessage(activeMsgId, buffer.toByteArray());
            reset();
            return done;
        }
        reset();
        return null;
    }
}
