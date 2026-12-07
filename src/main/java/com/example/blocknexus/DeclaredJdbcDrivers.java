package com.example.blocknexus;

import java.io.IOException;
import java.io.OutputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Driver;
import java.util.HexFormat;

final class DeclaredJdbcDrivers {
    private DeclaredJdbcDrivers() {}

    static Driver load(String driverClass, String artifactPath, String sha256) {
        Path cachedJar = Path.of("libraries").resolve(artifactPath);
        try {
            Path jar = Files.notExists(cachedJar) ? classpathJar(driverClass, cachedJar) : cachedJar;
            verify(jar, sha256);
            // The server's parent classloader can supply a different SQLite version.
            // Load the verified driver and its resources directly from the resolved JAR.
            var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader()) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    if (name.startsWith("org.slf4j.")) {
                        return DeclaredJdbcDrivers.class.getClassLoader().loadClass(name);
                    }
                    return super.findClass(name);
                }
            };
            try {
                return Class.forName(driverClass, true, loader)
                    .asSubclass(Driver.class).getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                try {
                    loader.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        } catch (IOException | URISyntaxException | NoSuchAlgorithmException | ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Could not load JDBC library " + cachedJar, e);
        }
    }

    private static Path classpathJar(String driverClass, Path cachedJar) throws IOException, URISyntaxException {
        // Maven tests resolve the same JARs on their classpath instead of in a server cache.
        String resource = driverClass.replace('.', '/') + ".class";
        var resources = DeclaredJdbcDrivers.class.getClassLoader().getResources(resource);
        while (resources.hasMoreElements()) {
            URL url = resources.nextElement();
            if ("jar".equals(url.getProtocol()) && url.openConnection() instanceof JarURLConnection connection
                && "file".equals(connection.getJarFileURL().getProtocol())) {
                Path jar = Path.of(connection.getJarFileURL().toURI());
                if (cachedJar.getFileName().equals(jar.getFileName())) return jar;
            }
        }
        throw new IOException("Server library is missing: " + cachedJar);
    }

    private static void verify(Path jar, String sha256) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(jar), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        if (!sha256.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new IOException("JDBC library SHA-256 mismatch: " + jar);
        }
    }
}
