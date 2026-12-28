package com.example.blocknexus;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class TransferOutbox implements AutoCloseable {
    private static final int FORMAT = 0x424E0001;
    private static final int ADMIN_FORMAT = 0x424E0002;
    private static final int UPGRADE_FORMAT = 0x424E0003;
    private static final String INTENT = ".intent";
    private static final String READY = ".ready";
    static final String CLEAR_NODE_CONTEXT = "clear node binding";
    private final Path directory;
    private final boolean ntfs;
    private final boolean overlapIntent;
    private final UUID writer = UUID.randomUUID();
    private long sequence;
    private FileChannel lease;
    private final ExecutorService staging = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("BlockNexus inventory staging").factory());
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
        ntfs = isWindowsNtfs(directory);
        overlapIntent = "Linux".equals(System.getProperty("os.name"))
            && directory.getFileSystem() == FileSystems.getDefault();
    }

    private static boolean isWindowsNtfs(Path directory) {
        if (java.io.File.separatorChar != '\\' || directory.getFileSystem() != FileSystems.getDefault()) return false;
        try {
            return "NTFS".equalsIgnoreCase(Files.getFileStore(directory).type());
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            return false;
        }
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
        staging.close();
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

    InventorySave inventorySave(Runnable save) {
        return new InventorySave(save);
    }

    // The worker only sees a path and encoded bytes. Never queue this on the SQL
    // writer, which may already be waiting on an earlier unconfirmed observation.
    private CompletableFuture<Path> stageReady(Entry entry, byte[] payload) {
        try {
            Path target = path(entry, READY);
            byte[] bytes = RecoveryRecord.READY.encode(payload);
            boolean resize = ntfs;
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return stageFile(target, bytes, resize);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            }, staging);
        } catch (java.util.concurrent.RejectedExecutionException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    // The private file has no recovery authority until the server thread publishes
    // it after Paper has flushed the world. Only stage the corrected quantity.
    final class WorldCandidate {
        private final Path target;
        private final CompletableFuture<Path> staged;

        WorldCandidate(Entry actual) throws IOException {
            target = path(actual, READY);
            staged = stageReady(actual, payload(actual));
        }

        void publish() throws IOException {
            try {
                moveFile(target, staged.join());
            } catch (java.util.concurrent.CompletionException failure) {
                throw new IOException("World transfer staging failed", failure.getCause());
            }
        }

        void discard(Throwable failure) {
            Path temporary = staged.exceptionally(error -> null).join();
            if (temporary != null) cleanup(temporary, failure);
        }
    }

    final class InventorySave implements AutoCloseable {
        private final Runnable save;
        private Entry prepared;
        private byte[] body;
        private CompletableFuture<Path> staged;
        private CompletableFuture<Path> superseded;

        private InventorySave(Runnable save) {
            this.save = save;
        }

        void prepare(Entry entry) throws IOException {
            if (superseded != null) throw new IllegalStateException("Inventory quantity already corrected");
            // Serialize once, but give each file its own role, checksum and durability barrier.
            prepared = null;
            body = payload(entry);
            if (overlapIntent) {
                // A partial effect starts a fresh pair. The first candidate is only ever discarded.
                superseded = staged;
                staged = stageReady(entry, body);
            }
            write(entry, INTENT, RecoveryRecord.INTENT.encode(body));
            prepared = entry;
        }

        void seal(Entry actual) throws IOException {
            if (!actual.equals(prepared)) throw new IllegalStateException("Unprepared inventory quantity");
            var ready = staged == null ? stageReady(actual, body) : staged;
            prepared = null;
            staged = null;
            try {
                save.run();
            } catch (RuntimeException | Error failure) {
                Path temporary = ready.exceptionally(error -> null).join();
                if (temporary != null) cleanup(temporary, failure);
                throw failure;
            }
            try {
                moveFile(path(actual, READY), ready.join());
            } catch (java.util.concurrent.CompletionException failure) {
                throw new IOException("Inventory staging failed", failure.getCause());
            }
        }

        @Override public void close() throws IOException {
            // Failed intent, cancelled/throwing effect, or unused full-quantity candidate.
            try {
                discard(staged);
            } finally {
                discard(superseded);
            }
        }

        private void discard(CompletableFuture<Path> candidate) throws IOException {
            if (candidate == null) return;
            Path unused = candidate.exceptionally(error -> null).join();
            if (unused != null) Files.deleteIfExists(unused);
        }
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
        boolean ready = file.toString().endsWith(READY);
        try (var input = (ready ? RecoveryRecord.READY : RecoveryRecord.INTENT).open(file)) {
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
            long previous = (long) balance - change;
            if (input.read() != -1 || !file.equals(path(entry, ready ? READY : INTENT))
                || operation <= 0 || bin.worldGroup().isBlank() || bin.material().isBlank()
                || change == Integer.MIN_VALUE || previous < Integer.MIN_VALUE || previous > Integer.MAX_VALUE
                || bindingSlot < -1 || bindingSlot >= NexusTrackingManager.PERSONAL_NODE_LIMIT
                || (entry.clearsBinding() && change != 0)
                || (entry.craftUpgrade() && (network != null || bindingSlot != -1
                    || bin.mode() != NexusTrackingManager.TrackingMode.PLAYER || !bin.material().equals("Nexus upgrade")
                    || change < 0 || change > 1 || balance < change || balance > NexusCapacity.TAG_LIMIT))) {
                throw new IOException("Invalid Nexus transfer record: " + file);
            }
            if (ready && !Files.notExists(path(entry, INTENT))) {
                Entry plan = read(path(entry, INTENT));
                int moved = Math.abs(change);
                if (moved > Math.abs(plan.change()) || !plan.withEffect(moved).equals(entry)) {
                    throw new IOException("Nexus ready record disagrees with its intent. Preserve both files: " + file);
                }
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
        var role = READY.equals(suffix) ? RecoveryRecord.READY : RecoveryRecord.INTENT;
        write(entry, suffix, role.encode(payload(entry)));
    }

    private void write(Entry entry, String suffix, byte[] bytes) throws IOException {
        Path target = path(entry, suffix);
        moveFile(target, stageFile(target, bytes, ntfs));
    }

    private static byte[] payload(Entry entry) throws IOException {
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
        return bytes.toByteArray();
    }

    // The default Windows provider maps SYNC to write-through. Keep the explicit force
    // for other providers. Both paths finish synchronizing before the atomic move.
    private static boolean useWriteThrough(Path file) {
        return java.io.File.separatorChar == '\\' && file.getFileSystem() == FileSystems.getDefault();
    }

    static void writeAtomically(Path target, byte[] bytes) throws IOException {
        moveFile(target, stageFile(target, bytes, false));
    }

    private static Path stageFile(Path target, byte[] bytes, boolean ntfs) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), "transfer-", ".tmp");
        try {
            boolean writeThrough = useWriteThrough(temporary);
            // Small NTFS files can reside inside the file record. Encourage nonresident
            // storage before write-through, without padding or changing the record format.
            // Both size changes affect only the empty, unpublished scratch file.
            if (ntfs && writeThrough && bytes.length < 1024) {
                try (var scratch = new java.io.RandomAccessFile(temporary.toFile(), "rw")) {
                    scratch.setLength(4096);
                    scratch.setLength(0);
                }
            }
            try (var channel = writeThrough
                ? FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.SYNC)
                : FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                if (channel.size() != bytes.length) throw new IOException("Unexpected Nexus temporary file length");
                if (!writeThrough) channel.force(true);
            }
            return temporary;
        } catch (IOException | RuntimeException failure) {
            cleanup(temporary, failure);
            throw failure;
        }
    }

    private static void moveFile(Path target, Path temporary) throws IOException {
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            cleanup(temporary, failure);
            throw failure;
        }
    }

    private static void cleanup(Path temporary, Throwable failure) {
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }
}
