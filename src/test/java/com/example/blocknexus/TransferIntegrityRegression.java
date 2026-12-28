package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.DataOutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.example.blocknexus.TransferLab.*;
import static org.junit.jupiter.api.Assertions.*;

class TransferIntegrityRegression {
    @TempDir Path root;

    @Test void standaloneLegacyBalanceMustAgreeWithStorageBeforeAnyReplay() throws Exception {
        Path file;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            lab.box.seal(lab.box.entry(A, STONE, null, 3, 3, -1, "earlier deposit"));
            var next = lab.box.entry(A, STONE, null, 7, 4, -1, "later deposit");
            file = TransferOutbox.directory(root).resolve("%020d-%s.ready".formatted(next.sequence(), next.writer()));
            try (var out = new DataOutputStream(Files.newOutputStream(file))) {
                out.writeInt(0x424E0001);
                out.writeUTF(next.writer().toString());
                out.writeLong(next.sequence());
                out.writeUTF(A.toString());
                out.writeUTF(GROUP);
                out.writeUTF("PLAYER");
                out.writeUTF("STONE");
                out.writeBoolean(false);
                out.writeInt(7 ^ 1);
                out.writeInt(4);
                out.writeInt(-1);
                out.writeUTF("later deposit");
            }
        }
        var damaged = Files.readAllBytes(file);
        for (int boot = 0; boot < 2; boot++) {
            try (var lab = new TransferLab(root)) {
                var failure = assertThrows(java.sql.SQLException.class, lab::recover);
                assertTrue(failure.getMessage().contains("balance"), failure.getMessage());
                assertEquals(0, lab.count("transfer_cursors"));
                assertEquals(0, lab.count("storage"));
                assertEquals(0, lab.count("lifetime_player_totals"));
                assertEquals(2, lab.box.ready().size());
                assertArrayEquals(damaged, Files.readAllBytes(file));
            }
        }
    }

    @Test void singleBitChangeToReadyBalanceMustNotMintStock() throws Exception {
        Path file;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var e = lab.box.entry(A, STONE, null, 4, 4, -1, "deposit");
            // Keep the original corruption reproduction independent of the current writer.
            for (String suffix : new String[]{".intent", ".ready"}) {
                var legacy = TransferOutbox.directory(root).resolve("%020d-%s%s".formatted(e.sequence(), e.writer(), suffix));
                try (var out = new DataOutputStream(Files.newOutputStream(legacy))) {
                    out.writeInt(0x424E0001);
                    out.writeUTF(e.writer().toString());
                    out.writeLong(e.sequence());
                    out.writeUTF(A.toString());
                    out.writeUTF(GROUP);
                    out.writeUTF("PLAYER");
                    out.writeUTF("STONE");
                    out.writeBoolean(false);
                    out.writeInt(4);
                    out.writeInt(4);
                    out.writeInt(-1);
                    out.writeUTF("deposit");
                }
            }
            file = lab.box.ready().getFirst();
        }
        try (var f = new RandomAccessFile(file.toFile(), "rw")) {
            assertEquals(0x424E0001, f.readInt());
            f.readUTF(); // writer
            f.readLong();
            for (int i = 0; i < 4; i++) f.readUTF(); // player, group, mode, material
            assertFalse(f.readBoolean()); // personal
            long offset = f.getFilePointer();
            assertEquals(4, f.readInt());
            f.seek(offset);
            f.writeInt(4 ^ 1);
        }
        try (var boot = new TransferLab(root)) {
            try {
                boot.recover();
            } catch (IOException rejected) {
                assertEquals(0, boot.count("transfer_cursors"));
                assertEquals(0, boot.count("storage"));
                assertEquals(1, boot.files(".ready").size());
                assertEquals(1, boot.files(".intent").size());
                return;
            }
            boot.clean();
            assertEquals(4, boot.sql("SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(1, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(4, boot.sql("SELECT amount FROM nexus_storage"), "only four items removed");
        }
    }
}
