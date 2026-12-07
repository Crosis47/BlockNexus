package com.example.blocknexus;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

final class PackArchive {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ENTRIES = 512;
    private static final byte[] PNG_SIGNATURE = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    private PackArchive() {}

    static Map<String, byte[]> read(Path file) throws IOException {
        if (Files.size(file) > MAX_BYTES) throw new IOException("Oversized archive " + file.getFileName());
        Map<String, byte[]> files = new LinkedHashMap<>();
        int remaining = MAX_BYTES;
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (zip.size() > MAX_ENTRIES) throw new IOException("Too many archive entries");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.startsWith("/") || name.contains("\\") || Arrays.asList(name.split("/")).contains("..")
                    || files.containsKey(name)) throw new IOException("Invalid or duplicate archive path " + name);
                byte[] content;
                try (var input = zip.getInputStream(entry)) {
                    content = input.readNBytes(remaining + 1);
                }
                if (content.length > remaining || content.length != entry.getSize() || crc(content) != entry.getCrc()) {
                    throw new IOException("Invalid size or checksum for " + name);
                }
                remaining -= content.length;
                files.put(name, content);
            }
        }
        return files;
    }

    static byte[] write(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            for (var file : files.entrySet()) {
                byte[] contents = file.getValue();
                ZipEntry entry = new ZipEntry(file.getKey());
                entry.setTimeLocal(LocalDateTime.of(1980, 1, 2, 0, 0));
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(contents.length);
                entry.setCrc(crc(contents));
                zip.putNextEntry(entry);
                zip.write(contents);
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }

    static byte[] require(Map<String, byte[]> files, String path) throws IOException {
        byte[] bytes = files.get(path);
        if (bytes == null || bytes.length == 0) throw new IOException("Missing pack asset " + path);
        return bytes;
    }

    static JsonObject json(byte[] contents, String path) throws IOException {
        try {
            return JsonParser.parseString(new String(contents, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("Invalid JSON in " + path, e);
        }
    }

    static void validateAssets(Map<String, byte[]> files) throws IOException {
        for (var file : files.entrySet()) {
            String path = file.getKey();
            if (path.endsWith(".json") || path.endsWith(".mcmeta")) json(file.getValue(), path);
            if (path.endsWith(".png") && (file.getValue().length < 33
                || !Arrays.equals(file.getValue(), 0, PNG_SIGNATURE.length, PNG_SIGNATURE, 0, PNG_SIGNATURE.length))) {
                throw new IOException("Invalid PNG in " + path);
            }
        }
    }

    private static long crc(byte[] content) {
        CRC32 crc = new CRC32();
        crc.update(content);
        return crc.getValue();
    }
}
