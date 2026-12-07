package io.github.watchsync;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import org.junit.Test;

public class CameraPreviewWireTest {
    @Test public void framesMatchTheWatchDecoderHeader() {
        byte[] h264 = {0, 0, 0, 1, 0x65, 0x10};
        ByteBuffer header = ByteBuffer.wrap(CameraPreviewWire.frameHeader(h264, true, 83_333L, 12));
        assertEquals(0x56494444, header.getInt());
        assertEquals(h264.length, header.getInt());
        assertEquals(1, header.getInt());
        assertEquals(83_333L, header.getLong());
        assertEquals(12, header.getInt());
        CRC32 crc = new CRC32();
        crc.update(h264);
        assertEquals((int) crc.getValue(), header.getInt());
        assertFalse(header.hasRemaining());
    }

    @Test public void controlFramesCanBeSplitWithoutLosingAlignment() throws IOException {
        var bytes = new ByteArrayOutputStream();
        bytes.write(ByteBuffer.allocate(12).put("RRP_".getBytes(StandardCharsets.US_ASCII)).putInt(4).putInt(27).array());
        CameraPreviewWire.sendControl(bytes, "KPAR");
        var input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals("RRP_", CameraPreviewWire.readControl(input));
        assertEquals("KPAR", CameraPreviewWire.readControl(input));
        assertThrows(EOFException.class, () -> CameraPreviewWire.readControl(input));
    }

    @Test public void rejectsOversizeAndTruncatedControlFrames() {
        byte[] header = ByteBuffer.allocate(8).putInt(0x4944525f).putInt(4097).array();
        assertThrows(IOException.class, () -> CameraPreviewWire.readControl(new DataInputStream(new ByteArrayInputStream(header))));
        header[6] = 0;
        assertThrows(EOFException.class, () -> CameraPreviewWire.readControl(new DataInputStream(new ByteArrayInputStream(header))));
    }

    @Test public void prependsParameterSetsOnlyWhenKeyframeLacksAnnexBSps() {
        byte[] spsPps = {0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, (byte) 0xce};
        byte[] idrOnly = {0, 0, 0, 1, 0x65, (byte) 0x88};
        byte[] combined = BluetoothCameraPreview.prependParameterSetsIfNeeded(idrOnly, spsPps);
        assertEquals(spsPps.length + idrOnly.length, combined.length);
        assertEquals(0x67, combined[4]);
        assertEquals(0x65, combined[spsPps.length + 4]);

        byte[] alreadyHasSps = {0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x65, (byte) 0x88};
        assertSame(alreadyHasSps, BluetoothCameraPreview.prependParameterSetsIfNeeded(alreadyHasSps, spsPps));
    }
}
