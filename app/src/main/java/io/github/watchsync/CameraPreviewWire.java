package io.github.watchsync;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.CRC32;

/** Wire format of the stock Watch7 controller's Bluetooth mirroring receiver. */
final class CameraPreviewWire {
    static final UUID MEDIA = UUID.fromString("bbe255c0-200a-11e0-ac64-0800200c9a66");
    static final UUID CONTROL = UUID.fromString("79910020-a8ec-11ed-afa1-0242ac120002");
    static final int SIZE = 640;
    static final String BLUETOOTH_PHONE_VERSION = "50101";
    private static final int MAX_CONTROL_PAYLOAD = 4096;

    static final int HEADER_SIZE = 28;

    static byte[] frameHeader(byte[] bytes, boolean key, long timestampUs, int sequence) {
        return headerBuffer(bytes, key, timestampUs, sequence).array();
    }

    static byte[] framePacket(byte[] bytes, boolean key, long timestampUs, int sequence) {
        byte[] header = frameHeader(bytes, key, timestampUs, sequence);
        byte[] packet = Arrays.copyOf(header, header.length + bytes.length);
        System.arraycopy(bytes, 0, packet, header.length, bytes.length);
        return packet;
    }

    private static ByteBuffer headerBuffer(byte[] bytes, boolean key, long timestampUs, int sequence) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return ByteBuffer.allocate(HEADER_SIZE).putInt(0x56494444).putInt(bytes.length)
            .putInt(key ? 1 : 0).putLong(timestampUs).putInt(sequence).putInt((int) crc.getValue());
    }

    static String readControl(DataInputStream input) throws IOException {
        byte[] marker = new byte[4];
        input.readFully(marker);
        int length = input.readInt();
        if (length < 0 || length > MAX_CONTROL_PAYLOAD) throw new IOException("Invalid camera control length");
        input.readFully(new byte[length]);
        return new String(marker, StandardCharsets.US_ASCII);
    }

    static void sendControl(OutputStream output, String command) throws IOException {
        byte[] marker = command.getBytes(StandardCharsets.US_ASCII);
        if (marker.length != 4) throw new IllegalArgumentException("Camera control commands are four bytes");
        output.write(ByteBuffer.allocate(8).put(marker).putInt(0).array());
        output.flush();
    }
}
