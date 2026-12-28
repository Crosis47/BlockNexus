package com.example.blocknexus;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32C;

/** Versioned envelope around the original payload. The role prevents renaming an intent into a ready record. */
enum RecoveryRecord {
    INTENT(0x42490101), READY(0x42520101), FILTER(0x46430101);

    private final int header;

    RecoveryRecord(int header) {
        this.header = header;
    }

    byte[] encode(byte[] payload) {
        var data = ByteBuffer.allocate(payload.length + 8).putInt(header).put(payload);
        var checksum = new CRC32C();
        checksum.update(data.array(), 0, data.position());
        return data.putInt((int) checksum.getValue()).array();
    }

    DataInputStream open(Path file) throws IOException {
        // Transfer fields use writeUTF (at most 65535 bytes each). Filter payloads are variable-length.
        if (this != FILTER && Files.size(file) > 1024 * 1024) {
            throw new IOException("Oversized Nexus transfer record: " + file);
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length < 4) throw new IOException("Truncated Nexus record: " + file);
        var data = ByteBuffer.wrap(bytes);
        if (data.getInt() != header) {
            // Only the caller's exact historical magic values are accepted by the payload decoder.
            return new DataInputStream(new ByteArrayInputStream(bytes));
        }
        if (bytes.length < 12) throw new IOException("Truncated Nexus record: " + file);
        var checksum = new CRC32C();
        checksum.update(bytes, 0, bytes.length - 4);
        if ((int) checksum.getValue() != data.getInt(bytes.length - 4)) {
            throw new IOException("Nexus recovery checksum mismatch. Preserve the damaged file: " + file);
        }
        return new DataInputStream(new ByteArrayInputStream(bytes, 4, bytes.length - 8));
    }
}
