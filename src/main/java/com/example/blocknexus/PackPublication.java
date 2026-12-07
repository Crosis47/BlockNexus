package com.example.blocknexus;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class PackPublication {
    private static final String JOURNAL = ".block-nexus-publication.zip";
    private static final String JOURNAL_VERSION = "version-1";

    @FunctionalInterface
    interface Validator {
        void validate(Path staged) throws IOException;
    }

    private PackPublication() {}

    static byte[] read(Path file) throws IOException {
        if (!Files.exists(file, NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > PackArchive.MAX_BYTES) {
            throw new IOException("Not a regular pack file of the expected size: " + file);
        }
        return Files.readAllBytes(file);
    }

    static void publish(Path file, byte[] bytes, Validator validator) throws IOException {
        Path staged = stage(file, bytes);
        try {
            validator.validate(staged);
            if (!Arrays.equals(bytes, read(file))) replace(staged, file);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    static void publishSet(Path root, Map<String, byte[]> files) throws IOException {
        if (Files.exists(root.resolve(JOURNAL), NOFOLLOW_LINKS)) {
            throw new IOException("Recover the interrupted Bedrock publication before exporting");
        }

        Map<String, byte[]> previous = new LinkedHashMap<>();
        Map<String, Path> staged = new LinkedHashMap<>();
        try {
            for (var file : files.entrySet()) {
                Path destination = root.resolve(file.getKey());
                byte[] old = read(destination);
                if (old != null) previous.put(file.getKey(), old);
                if (!Arrays.equals(old, file.getValue())) {
                    Path prepared = stage(destination, file.getValue());
                    staged.put(file.getKey(), prepared);
                    if (!Arrays.equals(file.getValue(), read(prepared))) {
                        throw new IOException("Staged Bedrock output differs from the validated asset: " + file.getKey());
                    }
                }
            }
            if (staged.isEmpty()) return;

            saveRollback(root, previous);
            try {
                for (var file : staged.entrySet()) replace(file.getValue(), root.resolve(file.getKey()));
                Files.delete(root.resolve(JOURNAL));
            } catch (IOException failure) {
                try {
                    recover(root, files.keySet());
                } catch (IOException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        } finally {
            for (Path file : staged.values()) Files.deleteIfExists(file);
        }
    }

    static void saveRollback(Path root, Map<String, byte[]> previous) throws IOException {
        Map<String, byte[]> backup = new LinkedHashMap<>(previous);
        backup.put(JOURNAL_VERSION, new byte[]{1});
        publish(root.resolve(JOURNAL), PackArchive.write(backup), PackArchive::read);
    }

    static boolean recover(Path root, Set<String> managed) throws IOException {
        Path journal = root.resolve(JOURNAL);
        if (!Files.exists(journal, NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(journal, NOFOLLOW_LINKS)) throw new IOException("Invalid pack journal " + journal);
        var previous = PackArchive.read(journal);
        if (!Arrays.equals(previous.remove(JOURNAL_VERSION), new byte[]{1}) || !managed.containsAll(previous.keySet())) {
            throw new IOException("Invalid Block Nexus pack recovery journal at " + journal);
        }
        for (String name : managed) {
            Path file = root.resolve(name);
            byte[] contents = previous.get(name);
            if (contents == null) {
                if (read(file) != null) Files.delete(file);
            } else {
                publish(file, contents, staged -> {});
            }
        }
        Files.delete(journal);
        return true;
    }

    private static Path stage(Path file, byte[] bytes) throws IOException {
        if (bytes.length > PackArchive.MAX_BYTES) throw new IOException("Oversized pack output " + file);
        Files.createDirectories(file.getParent());
        Path staged = Files.createTempFile(file.getParent(), ".block-nexus-", ".tmp");
        try (var channel = FileChannel.open(staged, StandardOpenOption.WRITE)) {
            ByteBuffer contents = ByteBuffer.wrap(bytes);
            while (contents.hasRemaining()) channel.write(contents);
            channel.force(true);
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        return staged;
    }

    private static void replace(Path staged, Path target) throws IOException {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
