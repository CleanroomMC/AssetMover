/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 * SPDX-License-Identifier: LGPL-3.0-only
 */

package com.cleanroommc.assetmover;

import com.cleanroommc.assetmover.api.GitHost;
import com.cleanroommc.launcherutils.LauncherGson;

import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

@ApiStatus.Internal
public final class AssetMoverHelper {

    private static final String USER_AGENT = "CleanroomMC/AssetMover/@{VERSION} (+https://github.com/CleanroomMC/AssetMover)";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private AssetMoverHelper() { }

    public static String curseForge(String projectId, String fileId) {
        String artifact = "curse-" + projectId;
        return "https://curse.cleanroommc.com/curse/maven/" + artifact + "/" + fileId + "/" + artifact + "-" + fileId +
            ".jar";
    }

    public static String modrinth(String projectId, String versionId) throws IOException {
        JsonArray files = json(
            "https://api.modrinth.com/v2/project/" + projectId + "/version/" + versionId, "mod-site",
            JsonObject.class
        ).getAsJsonArray("files");
        for (JsonElement file : files) {
            if (file.getAsJsonObject().get("primary").getAsBoolean()) {
                return file.getAsJsonObject().get("url").getAsString();
            }
        }
        return files.get(0).getAsJsonObject().get("url").getAsString();
    }

    public static GitHost gitea(String url) {
        String host = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return new GitHost() {

            @Override
            public String archiveUrl(String repository, String ref) {
                return host + "/" + repository + "/archive/" + ref + ".zip";
            }

            @Override
            public String releaseUrl(String repository, String tag, String fileName) {
                return host + "/" + repository + "/releases/download/" + tag + "/" + fileName;
            }

        };
    }

    public static GitHost gitlab(String url) {
        String host = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return new GitHost() {

            @Override
            public String archiveUrl(String repository, String ref) {
                String name = repository.substring(repository.lastIndexOf('/') + 1);
                return host + "/" + repository + "/-/archive/" + ref + "/" + name + "-" + ref.replace('/', '-') +
                    ".zip";
            }

            // GitLab release files are links rather than uploads, so they are looked up by name
            @Override
            public String releaseUrl(String repository, String tag, String fileName) throws IOException {
                JsonObject release = json(
                    host + "/api/v4/projects/" + URLEncoder.encode(repository, "UTF-8") + "/releases/" +
                        URLEncoder.encode(tag, "UTF-8"),
                    "git", JsonObject.class
                );
                for (JsonElement element : release.getAsJsonObject("assets").getAsJsonArray("links")) {
                    JsonObject link = element.getAsJsonObject();
                    if (fileName.equals(link.get("name").getAsString())) {
                        JsonElement direct = link.get("direct_asset_url");
                        return (direct != null ? direct : link.get("url")).getAsString();
                    }
                }
                throw new IOException("Release " + tag + " of " + repository + " has no file named " + fileName);
            }

        };
    }

    static <T> T json(String url, String source, Class<T> type) throws IOException {
        try (Reader reader = new InputStreamReader(connection(url, source).getInputStream(), StandardCharsets.UTF_8)) {
            return LauncherGson.read(reader, type);
        }
    }

    static <T> T json(Path file, Class<T> type) throws IOException {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return LauncherGson.read(reader, type);
        }
    }

    static Path download(
        String url, String source, boolean archive, boolean refresh, @Nullable String algorithm,
        @Nullable String checksum, Runnable onDownload
    ) throws IOException {
        String key = Hashing.sha256().hashUnencodedChars(url + "\n" + algorithm + "\n" + checksum).toString();
        Path directory = AssetMover.CACHE.resolve("downloads");
        String suffix = archive ? ".zip" : ".bin";
        Path cached = directory.resolve(key + suffix);
        if (!refresh && Files.isRegularFile(cached) && (checksum == null || matches(cached, algorithm, checksum))) {
            if (!archive) {
                return cached;
            }
            try (ZipFile ignored = new ZipFile(cached.toFile())) {
                return cached;
            } catch (ZipException e) {
                AssetMover.LOGGER.warn("Cached ZIP/JAR for {} is invalid and will be downloaded again", url);
            }
        }

        onDownload.run();
        HttpURLConnection connection = connection(url, source);
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(directory, "download-", suffix);
        long start = System.nanoTime();
        long received = 0;
        AssetMover.LOGGER.info("Downloading {} (0%)", url);
        try {
            try (InputStream in = connection.getInputStream(); OutputStream out = Files.newOutputStream(temp)) {
                long length = connection.getContentLengthLong();
                int lastPercent = 0;
                long lastUpdate = start;
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    received += read;
                    if (length > 0) {
                        int percent = (int) (100.0 * received / length);
                        if (percent >= lastPercent + 10 && percent < 100) {
                            AssetMover.LOGGER.info("Downloading {} ({}%)", url, percent);
                            lastPercent = percent;
                        }
                    } else if (System.nanoTime() - lastUpdate >= TimeUnit.SECONDS.toNanos(5)) {
                        AssetMover.LOGGER.info("Downloading {} ({} bytes received)", url, received);
                        lastUpdate = System.nanoTime();
                    }
                }
                if (length >= 0 && received != length) {
                    throw new IOException("Expected " + length + " bytes but received " + received);
                }
            }

            if (archive) {
                try (ZipFile ignored = new ZipFile(temp.toFile())) {
                    // Reject invalid archives before publishing them to the cache
                } catch (ZipException e) {
                    throw new IOException("Response is an invalid ZIP/JAR (" + received + " bytes)", e);
                }
            }
            verify(temp, algorithm, checksum);
            try {
                Files.move(temp, cached, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, cached, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IOException("Could not download " + url + ": " + e.getMessage(), e);
        } finally {
            connection.disconnect();
            Files.deleteIfExists(temp);
        }
        AssetMover.LOGGER.info(
            "Downloaded {} (100%, {} bytes) in {} ms", url, received,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        );
        return cached;
    }

    static boolean matches(Path file, String algorithm, String checksum) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return BaseEncoding.base16().lowerCase().encode(digest.digest()).equalsIgnoreCase(checksum);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("Unknown hash algorithm " + algorithm, e);
        }
    }

    static void verify(Path file, @Nullable String algorithm, @Nullable String checksum) throws IOException {
        if (checksum != null && !matches(file, algorithm, checksum)) {
            throw new IOException(algorithm + " checksum of the download does not match " + checksum);
        }
    }

    static String algorithmOf(String checksum) {
        switch (checksum.length()) {
            case 32:
                return "MD5";
            case 40:
                return "SHA-1";
            case 64:
                return "SHA-256";
            case 128:
                return "SHA-512";
            default:
                throw new IllegalArgumentException("Cannot tell the hash algorithm of " + checksum);
        }
    }

    static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Connect and read timeouts come from {@code cleanroom.asset-mover.<source>.timeout}, in seconds.
     */
    private static HttpURLConnection connection(String url, String source) throws IOException {
        int timeout = (int) TimeUnit.SECONDS.toMillis(Integer.getInteger(
            "cleanroom.asset-mover." + source + ".timeout", DEFAULT_TIMEOUT_SECONDS
        ));
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(timeout);
        connection.setReadTimeout(timeout);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        return connection;
    }

}
