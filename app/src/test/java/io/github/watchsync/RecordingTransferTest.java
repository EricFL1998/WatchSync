package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class RecordingTransferTest {
    private static final byte[] AUDIO = "audio".getBytes(StandardCharsets.UTF_8);
    private static final String SHA256 = "6ed8919ce20490a5e3ad8630a4fab69475297abd07db73918dd5f36fcfaeb11b";
    @Rule public TemporaryFolder files = new TemporaryFolder();

    @Test public void acceptsSamsungExtensionsAndNormalizesForXiaomi() {
        assertNotNull(RecordingTransfer.entry("语音 001.M4A", 5, 1, SHA256));
        assertEquals("Galaxy Watch - Clip - 6ed8919ce204.3gpp", RecordingTransfer.destinationName(
            RecordingTransfer.entry("Clip.3ga", 5, 1, SHA256)));
        assertNull(RecordingTransfer.entry("picture.jpg", 5, 1, SHA256));
    }

    @Test public void refusesPathsAndUnfinishedFiles() {
        assertNull(RecordingTransfer.entry("../clip.m4a", 5, 1, SHA256));
        assertNull(RecordingTransfer.entry(".clip.m4a", 5, 1, SHA256));
        assertNull(RecordingTransfer.entry("path\\clip.m4a", 5, 1, SHA256));
        assertNull(RecordingTransfer.entry("clip.m4a", 0, 1, SHA256));
        assertNull(RecordingTransfer.entry("clip.m4a", 5, 1, "abc"));
    }

    @Test public void acceptsOnlyAFileDirectlyInsideTheStockWatchFolder() throws Exception {
        File stock = files.newFolder("Watch");
        File good = new File(stock, "clip.m4a");
        assertTrue(good.createNewFile());
        assertEquals(good.getCanonicalFile(), RecordingTransfer.sourceFile(stock, good));
        assertNull(RecordingTransfer.sourceFile(stock, files.newFile("clip.m4a")));
        assertNull(RecordingTransfer.sourceFile(stock, new File(stock, "../clip.m4a")));
    }

    @Test public void verifiedCopyRejectsReplacementAndTruncation() throws Exception {
        RecordingTransfer.Entry expected = RecordingTransfer.entry("clip.m4a", 5, 1, SHA256);
        var copy = new ByteArrayOutputStream();
        var signature = RecordingTransfer.read(new ByteArrayInputStream(AUDIO), copy, expected.size());
        assertTrue(signature.matches(expected));
        assertEquals("audio", copy.toString(StandardCharsets.UTF_8));
        assertFalse(RecordingTransfer.read(new ByteArrayInputStream(new byte[5]), null, 5).matches(expected));
        assertFalse(RecordingTransfer.read(new ByteArrayInputStream(new byte[4]), null, 5).matches(expected));
        assertNull(RecordingTransfer.read(new ByteArrayInputStream(new byte[6]), null, 5));
    }

    @Test public void changedMediaCopyFallsBackToVerifiedSamsungFile() throws Exception {
        var expected = RecordingTransfer.entry("clip.m4a", 5, 1, SHA256);
        File staged = files.newFile("staged.part");
        var signature = RecordingTransfer.stage(expected, staged,
            () -> new ByteArrayInputStream(new byte[5]), () -> new ByteArrayInputStream(AUDIO));
        assertNotNull(signature);
        assertTrue(signature.matches(expected));
        assertEquals("audio", java.nio.file.Files.readString(staged.toPath()));
    }

    @Test public void twoMismatchedSourcesDoNotProduceAVerifiedCopy() throws Exception {
        var expected = RecordingTransfer.entry("clip.m4a", 5, 1, SHA256);
        assertNull(RecordingTransfer.stage(expected, files.newFile("failed.part"),
            () -> new ByteArrayInputStream(new byte[5]), () -> new ByteArrayInputStream(new byte[4])));
    }

    @Test public void sameFilenameAndLengthCannotOverwriteDifferentContents() {
        var first = RecordingTransfer.entry("clip.m4a", 5, 1, SHA256);
        var second = RecordingTransfer.entry("clip.m4a", 5, 1, "a".repeat(64));
        assertFalse(RecordingTransfer.destinationName(first).equals(RecordingTransfer.destinationName(second)));
    }
}
