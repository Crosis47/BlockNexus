package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import static com.example.blocknexus.TransferLab.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryRecordTest {
    @TempDir Path root;

    @Test void smallAndLargeReplacementsKeepExactWireLength() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var entry = lab.box.entry(A, STONE, null, 4, 4, -1, "");
            lab.box.prepare(entry);
            Path intent = lab.box.unconfirmed().getFirst();
            int overhead = Math.toIntExact(Files.size(intent));
            for (int size : new int[]{1023, 1024, 1025, 8192, 220}) {
                var next = new TransferOutbox.Entry(entry.writer(), entry.sequence(), A, STONE, null, 4, 4,
                    -1, "x".repeat(size - overhead), null, false);
                lab.box.prepare(next);
                lab.box.seal(next);
                Path ready = lab.box.ready().getFirst();
                for (Path file : new Path[]{intent, ready}) {
                    assertEquals(size, Files.size(file));
                    assertEquals(next, lab.box.read(file));
                }
                assertTrue(lab.files(".tmp").isEmpty());
            }
        }
    }

    @Test void singleBitChangeToStandaloneReadyBalanceCannotMintStock() throws Exception {
        Path file;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            lab.box.seal(lab.box.entry(A, STONE, null, 4, 4, -1, "deposit"));
            file = lab.box.ready().getFirst();
        }
        try (var f = new RandomAccessFile(file.toFile(), "rw")) {
            assertEquals(0x42520101, f.readInt());
            assertEquals(0x424E0001, f.readInt());
            f.readUTF();
            f.readLong();
            for (int i = 0; i < 4; i++) f.readUTF();
            assertFalse(f.readBoolean());
            long offset = f.getFilePointer();
            assertEquals(4, f.readInt());
            f.seek(offset);
            f.writeInt(4 ^ 1);
        }
        assertBlocked(file);
    }

    @ParameterizedTest
    @ValueSource(strings = {"intent", "ready", "filter", "renamed", "mismatch", "overdelivery", "invalid-slot"})
    void damageStopsWholeBatchBeforeAnyClaim(String damage) throws Exception {
        Path file;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            StorageTestFixture.seal(lab.box, lab.box.entry(B, STONE, null, 2, 2, -1, "earlier"));
            var plan = lab.box.entry(A, STONE, null, 4, 4, damage.equals("invalid-slot") ? 999 : -1, "offer");
            lab.box.prepare(plan);
            Path intent = lab.box.unconfirmed().getFirst();
            if (damage.equals("renamed")) {
                file = Files.move(intent, intent.resolveSibling(intent.getFileName().toString().replace(".intent", ".ready")));
            } else {
                var actual = switch (damage) {
                    case "overdelivery" -> plan.withEffect(5);
                    case "mismatch" -> new TransferOutbox.Entry(plan.writer(), plan.sequence(), B, STONE, null,
                        4, 4, -1, plan.context(), null, false);
                    default -> plan.withEffect(3);
                };
                lab.box.seal(actual);
                file = lab.files(".ready").getLast();
                if (damage.equals("filter")) {
                    lab.box.filterCustody().save(new VoidFilterCustody.Entry(UUID.randomUUID(), A, false,
                        "STONE", "sample", 1, VoidFilterCustody.State.DELIVERING));
                    file = lab.files(".filter").getFirst();
                }
                if (damage.equals("intent")) file = intent;
                if (damage.equals("filter") || damage.equals("intent") || damage.equals("ready")) {
                    var bytes = Files.readAllBytes(file);
                    bytes[bytes.length - 5] ^= 1;
                    Files.write(file, bytes);
                }
            }
        }
        assertBlocked(file);
        try (var lab = new TransferLab(root)) {
            assertEquals(2, lab.files(".ready").size());
            assertEquals(damage.equals("renamed") ? 1 : 2, lab.files(".intent").size());
        }
    }

    private void assertBlocked(Path file) throws Exception {
        var damaged = Files.readAllBytes(file);
        for (int retry = 0; retry < 2; retry++) {
            try (var boot = new TransferLab(root)) {
                assertThrows(IOException.class, boot::recover);
                assertEquals(0, boot.count("storage"));
                assertEquals(0, boot.count("transfer_cursors"));
                assertEquals(0, boot.count("lifetime_player_totals"));
                assertArrayEquals(damaged, Files.readAllBytes(file));
            }
        }
    }

    @Test void legacyAdminUpgradeAndFilterRemainReadable() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var audit = new TransferOutbox.AdminAudit(new StorageManager.AdminActor(B, "Alex"), 10);
            var admin = lab.box.entry(A, STONE, null, 5, 5, -1, "offer", audit);
            lab.box.prepare(admin);
            var upgrade = lab.box.craftUpgrade(A, GROUP, 3, "legacy");
            StorageTestFixture.seal(lab.box, upgrade);
            var sample = new VoidFilterCustody.Entry(UUID.randomUUID(), A, true, "STONE", "sample", 1,
                VoidFilterCustody.State.TAKING_OFFER);
            lab.box.filterCustody().save(sample);
            for (String suffix : new String[]{".intent", ".ready", ".filter"}) {
                for (var file : lab.files(suffix)) {
                    var bytes = Files.readAllBytes(file);
                    Files.write(file, Arrays.copyOfRange(bytes, 4, bytes.length - 4));
                }
            }
            assertEquals(sample, new VoidFilterCustody(TransferOutbox.directory(root)).entry(sample.id()));
            lab.box.resolve(lab.box.unconfirmed().getFirst().getFileName().toString(), 3);
            assertEquals(admin.withEffect(3), lab.box.read(lab.box.ready().getFirst()));
            assertEquals(upgrade, lab.box.read(lab.box.ready().getLast()));
        }
    }

    @Test void damagedFilterCannotBeResolvedByTheOfflineTool() throws Exception {
        Path file;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            lab.box.filterCustody().save(new VoidFilterCustody.Entry(UUID.randomUUID(), A, true,
                "STONE", "sample", 1, VoidFilterCustody.State.TAKING_OFFER));
            file = lab.files(".filter").getFirst();
        }
        var bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        assertThrows(IOException.class, () -> resolve(root, file.getFileName().toString(), 0));
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }
}
