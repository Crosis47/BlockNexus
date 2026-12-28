package com.example.blocknexus;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Local sample custody, with a SQL receipt for edits that crossed the commit boundary. */
final class VoidFilterCustody {
    static final String RECEIPTS = "nexus_trash_filter_edits";
    private static final String SUFFIX = ".filter";
    private static final int FORMAT = 0x424E0101;

    enum State { TAKING_OFFER, RESERVED, COMMITTING, RETURN, DELIVERING }

    record Entry(UUID id, UUID player, boolean offer, String material, String serialized, int amount, State state) {
        Entry withState(State next) {
            return new Entry(id, player, offer, material, serialized, amount, next);
        }
    }

    private final Path directory;
    private final Map<UUID, Entry> entries = new ConcurrentHashMap<>();

    VoidFilterCustody(Path directory) throws IOException {
        this.directory = directory;
        try (var files = Files.list(directory)) {
            for (var file : files.filter(path -> path.getFileName().toString().endsWith(SUFFIX)).toList()) {
                Entry entry = read(file);
                entries.put(entry.id(), entry);
            }
        }
    }

    List<Entry> entries() {
        return List.copyOf(entries.values());
    }

    List<Entry> returns(UUID player) {
        return entries.values().stream()
            .filter(entry -> entry.state() == State.RETURN && entry.player().equals(player)).toList();
    }

    Entry entry(UUID id) {
        return entries.get(id);
    }

    boolean blocksEdit(UUID player) {
        return entries.values().stream().anyMatch(entry -> entry.player().equals(player) && entry.state() != State.RETURN);
    }

    void save(Entry entry) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(FORMAT);
            output.writeUTF(entry.id().toString());
            output.writeUTF(entry.player().toString());
            output.writeBoolean(entry.offer());
            output.writeUTF(entry.material());
            output.writeInt(entry.amount());
            output.writeUTF(entry.state().name());
            output.write(entry.serialized().getBytes(StandardCharsets.UTF_8));
        }
        TransferOutbox.writeAtomically(path(entry), RecoveryRecord.FILTER.encode(bytes.toByteArray()));
        entries.put(entry.id(), entry);
    }

    private Entry read(Path file) throws IOException {
        try (var input = RecoveryRecord.FILTER.open(file)) {
            if (input.readInt() != FORMAT) throw new IOException("Unrecognised Void Filter custody record: " + file);
            UUID id = UUID.fromString(input.readUTF());
            UUID player = UUID.fromString(input.readUTF());
            boolean offer = input.readBoolean();
            String material = input.readUTF();
            int amount = input.readInt();
            State state = State.valueOf(input.readUTF());
            String serialized = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(input.readAllBytes())).toString();
            var entry = new Entry(id, player, offer, material, serialized, amount, state);
            if (!file.equals(path(entry)) || amount < 0 || (amount == 0) != serialized.isEmpty()
                || (state == State.TAKING_OFFER && !offer)
                || (amount == 0 && (offer || state == State.RETURN || state == State.DELIVERING))) {
                throw new IOException("Invalid Void Filter custody record: " + file);
            }
            return entry;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid Void Filter custody record: " + file, failure);
        }
    }

    private Path path(Entry entry) {
        return directory.resolve(filename(entry));
    }

    private static String filename(Entry entry) {
        return entry.id() + SUFFIX;
    }

    private void remove(Entry entry) throws IOException {
        Files.deleteIfExists(path(entry));
        entries.remove(entry.id());
    }

    void finishEdit(Entry entry, boolean committed) throws IOException {
        if (entry.amount() > 0 && entry.offer() != committed) {
            save(entry.withState(State.RETURN));
        } else {
            remove(entry);
        }
    }

    void finishDelivery(Entry entry, int delivered) throws IOException {
        if (delivered < 0 || delivered > entry.amount()) throw new IllegalArgumentException("Invalid delivered amount");
        if (delivered == entry.amount()) {
            remove(entry);
        } else {
            save(new Entry(entry.id(), entry.player(), entry.offer(), entry.material(), entry.serialized(),
                entry.amount() - delivered, State.RETURN));
        }
    }

    static boolean unconfirmed(Entry entry) {
        return entry.state() == State.TAKING_OFFER || entry.state() == State.DELIVERING;
    }

    static String describe(Entry entry) {
        return "%s player=%s material=%s planned=%d state=%s".formatted(filename(entry), entry.player(),
            entry.material(), entry.amount(), entry.state());
    }

    void resolve(String filename, int moved) throws IOException {
        Entry entry = entries.values().stream().filter(VoidFilterCustody::unconfirmed)
            .filter(candidate -> filename(candidate).equals(filename)).findFirst()
            .orElseThrow(() -> new IOException("No unconfirmed Void Filter handoff named " + filename));
        if (moved < 0 || moved > entry.amount()) throw new IOException("Moved amount is outside the original sample quantity.");
        if (entry.state() == State.TAKING_OFFER) {
            finishEdit(entry, moved == 0);
        } else {
            finishDelivery(entry, moved);
        }
    }

    static void ensureSchema(Connection connection, StorageDatabase database) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS " + RECEIPTS
                + " (uuid VARCHAR(36) NOT NULL PRIMARY KEY, edit_id VARCHAR(36) NOT NULL)" + database.tableOptions());
            if (!database.isRemote()) return;
            try (var rows = sql.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                + "AND engine='InnoDB' AND table_name IN ('nexus_trash_filter','" + RECEIPTS + "')")) {
                if (!rows.next() || rows.getInt(1) != 2) throw new SQLException("Void Filter tables must use InnoDB.");
            }
        }
    }

    static void recordCommit(Connection connection, StorageDatabase database, Entry entry) throws SQLException {
        try (var sql = connection.prepareStatement("INSERT INTO " + RECEIPTS + " (uuid, edit_id) VALUES (?,?) "
            + database.upsert("uuid", "edit_id"))) {
            sql.setString(1, entry.player().toString());
            sql.setString(2, entry.id().toString());
            sql.executeUpdate();
        }
    }

    static boolean wasCommitted(Connection connection, StorageDatabase database, Entry entry) throws SQLException {
        // For a remote commit, lock the receipt so an outstanding commit cannot race an absent-row result.
        boolean remote = database.isRemote();
        if (remote) connection.setAutoCommit(false);
        try (var sql = connection.prepareStatement("SELECT edit_id FROM " + RECEIPTS + " WHERE uuid=?"
            + (remote ? " FOR UPDATE" : ""))) {
            sql.setString(1, entry.player().toString());
            try (var rows = sql.executeQuery()) {
                return rows.next() && entry.id().toString().equals(rows.getString(1));
            }
        } finally {
            if (remote) connection.rollback();
        }
    }
}
