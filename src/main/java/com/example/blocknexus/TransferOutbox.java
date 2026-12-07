package com.example.blocknexus;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;

final class TransferOutbox implements AutoCloseable {
    private static final int FORMAT = 0x424E0001;
    private static final int ADMIN_FORMAT = 0x424E0002;
    private static final int UPGRADE_FORMAT = 0x424E0003;
    private static final String INTENT = ".intent";
    private static final String READY = ".ready";
    static final String CLEAR_NODE_CONTEXT = "clear node binding";
    private final Path directory;
    private final UUID writer = UUID.randomUUID();
    private long sequence;
    private FileChannel lease;
    private VoidFilterCustody filterCustody;

    record AdminAudit(StorageManager.AdminActor actor, long timestamp) {}

    record Entry(UUID writer, long sequence, UUID player, NetworkedBins.Bin bin, UUID network,
                 int balance, int change, int bindingSlot, String context, AdminAudit adminAudit, boolean craftUpgrade) {
        boolean clearsBinding() {
            return bindingSlot >= 0 && CLEAR_NODE_CONTEXT.equals(context);
        }

        String bindingMaterial() {
            return clearsBinding() ? NexusTrackingManager.EMPTY_MARKER : bin.material();
        }

        Entry withEffect(int actual) {
            int signed = change < 0 ? -actual : actual;
            return new Entry(writer, sequence, player, bin, network, balance - change + signed,
                signed, bindingSlot, context, adminAudit, craftUpgrade);
        }
    }

    TransferOutbox(Path directory) throws IOException {
        this.directory = directory;
        Files.createDirectories(directory);
    }

    static Path directory(Path pluginDirectory) {
        return pluginDirectory.resolve("transfer-outbox");
    }

    VoidFilterCustody filterCustody() throws IOException {
        if (filterCustody == null) filterCustody = new VoidFilterCustody(directory);
        return filterCustody;
    }

    void acquire() throws IOException {
        var channel = FileChannel.open(directory.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) throw new IOException("Nexus transfer outbox already has a writer: " + directory);
            lease = channel;
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        if (lease != null) lease.close();
    }

    Entry entry(UUID player, NetworkedBins.Bin bin, UUID network, int balance, int change, int bindingSlot,
                String context) {
        return entry(player, bin, network, balance, change, bindingSlot, context, null);
    }

    Entry entry(UUID player, NetworkedBins.Bin bin, UUID network, int balance, int change, int bindingSlot,
                String context, AdminAudit adminAudit) {
        return new Entry(writer, ++sequence, player, bin, network, balance, change, bindingSlot, context, adminAudit, false);
    }

    Entry craftUpgrade(UUID player, String group, int slots, String token) {
        var scope = new NetworkedBins.Bin(group, NexusTrackingManager.TrackingMode.PLAYER, "Nexus upgrade");
        return new Entry(writer, ++sequence, player, scope, null, slots, 1, -1,
            "craft Nexus upgrade to " + slots + " (" + token + ")", null, true);
    }

    void prepare(Entry entry) throws IOException {
        write(entry, INTENT);
    }

    void seal(Entry entry) throws IOException {
        write(entry, READY);
    }

    void discardIntent(Entry entry) throws IOException {
        Files.deleteIfExists(path(entry, INTENT));
    }

    void acknowledge(Entry entry) throws IOException {
        // An interruption between deletions must still leave a replayable, idempotent record.
        discardIntent(entry);
        Files.deleteIfExists(path(entry, READY));
    }

    List<Path> ready() throws IOException {
        var unconfirmed = unconfirmed();
        if (!unconfirmed.isEmpty()) {
            Path file = unconfirmed.getFirst();
            Entry entry = read(file);
            throw new IOException("Unconfirmed inventory effect in " + file + " for " + entry.player()
                + " (" + entry.change() + " " + entry.bin().material() + ", " + entry.context() + "). "
                + "Keep this file and reconcile the physical items before reopening the Nexus.");
        }
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.getFileName().toString().endsWith(READY)).sorted().toList();
        }
    }

    List<Path> unconfirmed() throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.getFileName().toString().endsWith(INTENT)).sorted()
                .filter(file -> {
                    String name = file.getFileName().toString();
                    return Files.notExists(file.resolveSibling(name.substring(0, name.length() - INTENT.length()) + READY));
                }).toList();
        }
    }

    void resolve(String intentName, int moved) throws IOException {
        Path intent = unconfirmed().stream().filter(file -> file.getFileName().toString().equals(intentName))
            .findFirst().orElseThrow(() -> new IOException("No unconfirmed Nexus intent named " + intentName));
        Entry entry = read(intent);
        if (moved < 0 || moved > Math.abs(entry.change())) {
            throw new IOException("Moved amount is outside the original transfer quantity.");
        }
        if (moved == 0) discardIntent(entry);
        else seal(entry.withEffect(moved));
    }

    Entry read(Path file) throws IOException {
        try (var input = new DataInputStream(Files.newInputStream(file))) {
            int format = input.readInt();
            if (format != FORMAT && format != ADMIN_FORMAT && format != UPGRADE_FORMAT) {
                throw new IOException("Unrecognised Nexus transfer format: " + file);
            }
            UUID writerId = UUID.fromString(input.readUTF());
            long operation = input.readLong();
            UUID player = UUID.fromString(input.readUTF());
            var bin = new NetworkedBins.Bin(input.readUTF(),
                NexusTrackingManager.TrackingMode.valueOf(input.readUTF()), input.readUTF());
            UUID network = input.readBoolean() ? UUID.fromString(input.readUTF()) : null;
            int balance = input.readInt();
            int change = input.readInt();
            int bindingSlot = input.readInt();
            String context = input.readUTF();
            AdminAudit audit = format == ADMIN_FORMAT
                ? new AdminAudit(new StorageManager.AdminActor(UUID.fromString(input.readUTF()), input.readUTF()), input.readLong())
                : null;
            var entry = new Entry(writerId, operation, player, bin, network, balance, change, bindingSlot, context, audit,
                format == UPGRADE_FORMAT);
            if (input.read() != -1 || !file.equals(path(entry, file.toString().endsWith(READY) ? READY : INTENT))) {
                throw new IOException("Invalid Nexus transfer record: " + file);
            }
            return entry;
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid Nexus transfer record: " + file, e);
        }
    }

    private Path path(Entry entry, String suffix) {
        return directory.resolve("%020d-%s%s".formatted(entry.sequence(), entry.writer(), suffix));
    }

    private void write(Entry entry, String suffix) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            AdminAudit audit = entry.adminAudit();
            int format = entry.craftUpgrade() ? UPGRADE_FORMAT : audit == null ? FORMAT : ADMIN_FORMAT;
            output.writeInt(format);
            output.writeUTF(entry.writer().toString());
            output.writeLong(entry.sequence());
            output.writeUTF(entry.player().toString());
            output.writeUTF(entry.bin().worldGroup());
            output.writeUTF(entry.bin().mode().name());
            output.writeUTF(entry.bin().material());
            output.writeBoolean(entry.network() != null);
            if (entry.network() != null) output.writeUTF(entry.network().toString());
            output.writeInt(entry.balance());
            output.writeInt(entry.change());
            output.writeInt(entry.bindingSlot());
            output.writeUTF(entry.context());
            if (audit != null) {
                output.writeUTF(audit.actor().uuid().toString());
                output.writeUTF(audit.actor().name());
                output.writeLong(audit.timestamp());
            }
        }
        writeAtomically(path(entry, suffix), bytes.toByteArray());
    }

    static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), "transfer-", ".tmp");
        try {
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
