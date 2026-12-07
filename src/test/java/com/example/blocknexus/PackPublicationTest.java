package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PackPublicationTest {
    private static final String JAVA_RESOURCE = "java/block-nexus-java.zip";
    @TempDir Path temp;

    @Test
    void invalidOrInterruptedJavaExportLeavesTheLastZip() throws Exception {
        Path pack = temp.resolve("block-nexus-java.zip");
        byte[] expected = resource(JAVA_RESOURCE);
        PackPublication.publish(pack, expected, JavaNexusPack::validate);
        Path interrupted = temp.resolve(".block-nexus-interrupted.tmp");
        Files.write(interrupted, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> PackPublication.publish(pack, new byte[]{80, 75}, JavaNexusPack::validate));
        assertArrayEquals(expected, Files.readAllBytes(pack));
        var marker = FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(pack, marker);
        PackPublication.publish(pack, expected, JavaNexusPack::validate);
        assertEquals(marker, Files.getLastModifiedTime(pack));
    }

    @Test
    void bedrockReleasePreservesBytesAndRejectsBrokenMappings() throws Exception {
        NexusPlugin plugin = bundledAssets();
        var release = BedrockNexusAppearance.prepare(plugin, temp);
        release.publish(temp, false);
        byte[] expected = release.pack();
        assertEquals("1.0.2", release.version());
        Path pack = temp.resolve(BedrockNexusAppearance.PACK);
        assertArrayEquals(expected, Files.readAllBytes(pack));
        Path books = temp.resolve(BedrockNexusAppearance.BOOKS);
        assertArrayEquals(resource("bedrock/book-mappings.json"), Files.readAllBytes(books));

        var marker = FileTime.fromMillis(1_700_000_000_000L);
        for (String file : outputs()) Files.setLastModifiedTime(temp.resolve(file), marker);
        BedrockNexusAppearance.prepare(plugin, temp).publish(temp, false);
        for (String file : outputs()) assertEquals(marker, Files.getLastModifiedTime(temp.resolve(file)));

        String invalid = new String(resource("bedrock/mappings.json"), StandardCharsets.UTF_8)
            .replace("\"icon\": \"blocknexus:back_arrow\"", "\"icon\": \"blocknexus:missing\"");
        when(plugin.getResource("bedrock/mappings.json")).thenAnswer(call ->
            new ByteArrayInputStream(invalid.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IOException.class, () -> BedrockNexusAppearance.prepare(plugin, temp));
        assertArrayEquals(expected, Files.readAllBytes(pack));
        assertArrayEquals(resource("bedrock/mappings.json"), Files.readAllBytes(temp.resolve(BedrockNexusAppearance.MAPPINGS)));
        assertArrayEquals(resource("bedrock/book-mappings.json"), Files.readAllBytes(books));
        release.publish(temp, true);
        assertTrue(PackArchive.json(Files.readAllBytes(books), "native books").getAsJsonObject("items").isEmpty());
        assertEquals(marker, Files.getLastModifiedTime(pack));
    }

    @Test
    void interruptedBedrockCommitRollsBackTheWholeSet() throws Exception {
        BedrockNexusAppearance.prepare(bundledAssets(), temp).publish(temp, false);
        var previous = new LinkedHashMap<String, byte[]>();
        for (String path : outputs()) previous.put(path, Files.readAllBytes(temp.resolve(path)));
        Files.writeString(temp.resolve("custom_mappings/operator-owned.json"), "{}");
        PackPublication.saveRollback(temp, previous);
        Files.write(temp.resolve(BedrockNexusAppearance.PACK), new byte[]{1, 2, 3});
        Files.delete(temp.resolve(BedrockNexusAppearance.BOOKS));
        assertTrue(PackPublication.recover(temp, outputs()));
        assertFalse(PackPublication.recover(temp, outputs()));
        for (var file : previous.entrySet()) assertArrayEquals(file.getValue(), Files.readAllBytes(temp.resolve(file.getKey())));
        assertEquals("{}", Files.readString(temp.resolve("custom_mappings/operator-owned.json")));
    }

    @Test
    void interruptionOnFirstBedrockPublicationRemovesOnlyUncommittedOutputs() throws Exception {
        Path pack = temp.resolve(BedrockNexusAppearance.PACK);
        Files.createDirectories(pack.getParent());
        PackPublication.saveRollback(temp, Map.of());
        Files.write(pack, new byte[]{1, 2, 3});
        assertTrue(PackPublication.recover(temp, outputs()));
        assertFalse(Files.exists(pack));
    }

    @Test
    void boundedEmbeddedHostServesGetHeadAndConditionalRequests() throws Exception {
        byte[] pack = resource(JAVA_RESOURCE);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(pack));
        try (var host = new JavaNexusPack.EmbeddedHost(new InetSocketAddress("127.0.0.1", 0), "/packs/block-nexus-java.zip", pack, digest);
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            URI url = URI.create("http://127.0.0.1:" + host.address().getPort() + "/packs/block-nexus-java.zip");
            var body = HttpResponse.BodyHandlers.ofByteArray();
            var get = client.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).GET().build(), body);
            assertEquals(200, get.statusCode());
            assertArrayEquals(pack, get.body());
            assertEquals("\"" + digest + "\"", get.headers().firstValue("ETag").orElseThrow());

            var head = client.send(HttpRequest.newBuilder(url).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), body);
            assertEquals(200, head.statusCode());
            assertEquals(pack.length, head.headers().firstValueAsLong("Content-Length").orElseThrow());
            assertEquals(0, head.body().length);

            var modified = client.send(HttpRequest.newBuilder(url).header("If-None-Match", "\"wrong\"").GET().build(), body);
            assertEquals(200, modified.statusCode());
            var cached = client.send(HttpRequest.newBuilder(url)
                .header("If-None-Match", "\"old\", W/\"" + digest + "\"").GET().build(), body);
            assertEquals(304, cached.statusCode());
            assertEquals(0, cached.body().length);
            assertEquals(digest, cached.headers().firstValue("ETag").orElseThrow().replace("\"", ""));
            assertEquals(404, client.send(HttpRequest.newBuilder(URI.create(url + ".old")).GET().build(), body).statusCode());
            assertEquals(405, client.send(HttpRequest.newBuilder(url).POST(HttpRequest.BodyPublishers.noBody()).build(), body).statusCode());
        }
    }

    private static Set<String> outputs() {
        return Set.of(BedrockNexusAppearance.PACK, BedrockNexusAppearance.MAPPINGS, BedrockNexusAppearance.BOOKS);
    }

    private static NexusPlugin bundledAssets() {
        NexusPlugin plugin = mock(NexusPlugin.class);
        when(plugin.getResource(anyString())).thenAnswer(call -> PackPublicationTest.class
            .getResourceAsStream("/" + call.getArgument(0, String.class)));
        return plugin;
    }

    private static byte[] resource(String name) throws IOException {
        try (var source = PackPublicationTest.class.getResourceAsStream("/" + name)) {
            assertNotNull(source, name);
            return source.readAllBytes();
        }
    }
}
