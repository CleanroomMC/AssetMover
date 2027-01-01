/*
 * Copyright (c) 2022-2026 CleanroomMC contributors
 * SPDX-License-Identifier: LGPL-3.0-only
 */

package com.cleanroommc.assetmover;

import com.cleanroommc.assetmover.api.AssetMoverAPI;
import com.cleanroommc.assetmover.api.AssetRequest;
import com.cleanroommc.assetmover.api.GitHost;
import com.cleanroommc.assetmover.api.ModSite;
import com.cleanroommc.assetmover.api.MoveAssetEvent;
import com.cleanroommc.assetmover.api.SingleAssetRequest;
import com.cleanroommc.launcherutils.MinecraftDirectory;
import com.cleanroommc.launcherutils.MojangEndpoints;
import com.cleanroommc.launcherutils.asset.AssetIndex;
import com.cleanroommc.launcherutils.manifest.VersionManifest;
import com.cleanroommc.launcherutils.version.AssetIndexInfo;
import com.cleanroommc.launcherutils.version.Download;
import com.cleanroommc.launcherutils.version.VersionJson;

import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import net.minecraft.launchwrapper.Launch;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.LoaderState;
import net.minecraftforge.fml.common.ProgressManager;
import net.minecraftforge.fml.common.ProgressManager.ProgressBar;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.ProviderNotFoundException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipError;
import java.util.zip.ZipException;

final class AssetMover implements AssetMoverAPI {

    static final Logger LOGGER = LogManager.getLogger("AssetMover");
    static final Path CACHE = Paths.get(System.getProperty(
        "cleanroom.cache.root.global", Paths.get(System.getProperty("user.home"), ".cleanroom", "cache").toString()
    ))
        .toAbsolutePath()
        .normalize()
        .resolve("assetmover");
    private static final Path GAME_DIR = (Launch.minecraftHome == null ? Paths.get(".") : Launch.minecraftHome.toPath())
        .toAbsolutePath()
        .normalize();
    static final Path PACK = CACHE.resolve("packs")
        .resolve(Hashing.sha256().hashUnencodedChars(GAME_DIR.toString()).toString());
    private static final Path LEGACY_PACK = GAME_DIR.resolve("assetmover");

    private static final String MAVEN_CENTRAL = "https://repo.maven.apache.org/maven2";
    private static final int THREADS = Integer.getInteger(
        "cleanroom.asset-mover.threads", Math.max(4, Runtime.getRuntime().availableProcessors() * 2)
    );

    private static boolean movedClientAssets;

    private final List<Request> requests = new ArrayList<>();
    private final Map<List<?>, CompletableFuture<?>> shared = new ConcurrentHashMap<>();
    private final BlockingQueue<Optional<Request>> progress = new LinkedBlockingQueue<>();

    private ExecutorService executor;

    /**
     * Custom Loading Screen refreshes packs before all mods have registered their listeners.
     */
    static void moveClientAssets() {
        if (movedClientAssets || !Loader.instance().hasReachedState(LoaderState.PREINITIALIZATION)) {
            return;
        }
        movedClientAssets = true;
        move(MoveAssetEvent.Client::new);
    }

    /**
     * Fires the event and blocks until every queued asset is in place.
     */
    static void move(Function<AssetMoverAPI, MoveAssetEvent> event) {
        AssetMover mover = new AssetMover();
        MinecraftForge.EVENT_BUS.post(event.apply(mover));
        mover.run();
    }

    private static void extract(Path archive, Map<String, String> assets, Object source) throws IOException {
        List<String> missing = new ArrayList<>();
        try (FileSystem fs = FileSystems.newFileSystem(archive, (ClassLoader) null)) {
            Path root = fs.getPath("/");
            Path folder = singleFolder(root);
            for (Map.Entry<String, String> asset : assets.entrySet()) {
                Path from = root.resolve(asset.getKey());
                if (!Files.exists(from) && folder != null) {
                    from = folder.resolve(asset.getKey());
                }
                if (Files.exists(from)) {
                    AssetMoverHelper.copy(from, PACK.resolve(asset.getValue()));
                } else {
                    missing.add(asset.getKey());
                }
            }
        } catch (ProviderNotFoundException e) {
            throw new IOException("Java's ZIP file system provider is unavailable while opening " + source, e);
        } catch (ZipException | ZipError e) {
            throw new IOException("Could not read ZIP/JAR from " + source + " (" + archive + ")", e);
        }
        if (!missing.isEmpty()) {
            throw new IOException("Could not find assets " + missing + " in " + source);
        }
    }

    /**
     * Archives such as GitHub's wrap everything in one folder, which paths are allowed to omit.
     */
    private static @Nullable
    Path singleFolder(Path root) throws IOException {
        try (Stream<Path> children = Files.list(root)) {
            List<Path> first = children.limit(2).collect(Collectors.toList());
            return first.size() == 1 && Files.isDirectory(first.get(0)) ? first.get(0) : null;
        }
    }

    @Override
    public AssetRequest fromJava(String version) {
        return new JavaAssets(version);
    }

    @Override
    public AssetRequest fromBedrock(String version) {
        return new Archive(
            "bedrock", Arrays.asList("bedrock", version), "Minecraft Bedrock " + version,
            () -> GitHost.GITHUB.archiveUrl("Mojang/bedrock-samples", "v" + version)
        );
    }

    @Override
    public AssetRequest fromModSite(ModSite site, String projectId, String fileId) {
        return new Archive(
            "mod-site", Arrays.asList(site, projectId, fileId), "mod site file " + projectId + "/" + fileId,
            () -> site.downloadUrl(projectId, fileId)
        );
    }

    @Override
    public AssetRequest fromGit(GitHost host, String repository, String ref) {
        return new Archive(
            "git", Arrays.asList(host, repository, ref), repository + "@" + ref,
            () -> host.archiveUrl(repository, ref)
        );
    }

    @Override
    public AssetRequest fromGitRelease(GitHost host, String repository, String tag, String fileName) {
        return new Archive(
            "git", Arrays.asList(host, repository, tag, fileName), repository + "@" + tag + "/" + fileName,
            () -> host.releaseUrl(repository, tag, fileName)
        );
    }

    @Override
    public AssetRequest fromMaven(String repositoryUrl, String coordinate) {
        String extension = "jar";
        int at = coordinate.indexOf('@');
        if (at >= 0) {
            extension = coordinate.substring(at + 1);
            coordinate = coordinate.substring(0, at);
        }
        String[] parts = coordinate.split(":");
        if (parts.length < 3 || parts.length > 4) {
            throw new IllegalArgumentException("Invalid maven coordinate " + coordinate);
        }
        String classifier = parts.length == 4 ? "-" + parts[3] : "";
        String repository = repositoryUrl.endsWith("/") ? repositoryUrl : repositoryUrl + "/";
        String url = repository + parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + parts[1] + "-" +
            parts[2] + classifier + "." + extension;
        return new Archive("maven", Arrays.asList("url", url), url, () -> url);
    }

    @Override
    public AssetRequest fromMavenCentral(String coordinate) {
        return fromMaven(MAVEN_CENTRAL, coordinate);
    }

    @Override
    public AssetRequest fromUrl(String archiveUrl) {
        return new Archive("url", Arrays.asList("url", archiveUrl), archiveUrl, () -> archiveUrl);
    }

    @Override
    public SingleAssetRequest fromUrlFile(String fileUrl, String destination) {
        return new SingleFile(fileUrl, destination);
    }

    void run() {
        if (Files.isDirectory(LEGACY_PACK) && !PACK.startsWith(LEGACY_PACK)) {
            try {
                if (Files.exists(PACK)) {
                    FileUtils.deleteDirectory(LEGACY_PACK.toFile());
                } else {
                    FileUtils.moveDirectory(LEGACY_PACK.toFile(), PACK.toFile());
                }
            } catch (IOException e) {
                LOGGER.warn("Could not move the old AssetMover pack from {} to the global cache", LEGACY_PACK, e);
            }
        }
        requests.removeIf(Request::isCached);
        if (requests.isEmpty()) {
            return;
        }
        long start = System.currentTimeMillis();
        executor = Executors.newFixedThreadPool(
            THREADS, new ThreadFactoryBuilder().setNameFormat("AssetMover #%d").setDaemon(true).build()
        );
        for (Request request : requests) {
            CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> request.start())
                .whenComplete((result, t) -> {
                    request.failure = t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
                    progress.add(Optional.of(request));
                });
        }
        ProgressBar bar = null;
        int failed = 0;
        try {
            for (int i = 0; i < requests.size();) {
                Optional<Request> update = progress.take();
                // Workers signal the first cache miss to make sure the loading thread touches progress bars
                if (!update.isPresent()) {
                    if (bar == null) {
                        bar = ProgressManager.push("AssetMover", requests.size() - i);
                    }
                    continue;
                }
                Request request = update.get();
                i++;
                if (bar != null) {
                    bar.step(request.toString());
                }
                Throwable failure = request.failure;
                if (failure != null) {
                    failed++;
                    LOGGER.error(
                        "Failed to move assets from {} ({}/{}): {}", request, i, requests.size(), failure.getMessage(),
                        failure
                    );
                } else if (request.downloaded) {
                    LOGGER.info("Finished {} ({}/{})", request, i, requests.size());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Interrupted while moving assets", e);
            return;
        } finally {
            if (bar != null) {
                ProgressManager.pop(bar);
            }
            executor.shutdownNow();
        }
        long elapsed = System.currentTimeMillis() - start;
        if (failed > 0) {
            LOGGER.warn("{} of {} asset requests failed in {} ms", failed, requests.size(), elapsed);
        } else if (bar != null) {
            LOGGER.info("Moved assets in {} ms", elapsed);
        }
    }

    private <T> CompletableFuture<T> async(Callable<T> task) {
        return CompletableFuture.supplyAsync(
            () -> {
                try {
                    return task.call();
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            },
            executor
        );
    }

    /**
     * Runs {@code task} once per {@code key} during a batch.
     */
    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<T> shared(List<?> key, Callable<T> task) {
        return (CompletableFuture<T>) shared.computeIfAbsent(key, k -> async(task));
    }

    private abstract class Request {

        boolean overwrite;
        boolean downloaded;
        @Nullable String algorithm;
        @Nullable String checksum;
        @Nullable Throwable failure;

        Request() {
            requests.add(this);
        }

        abstract boolean isCached();

        abstract CompletableFuture<?> start();

        synchronized void onDownload() {
            if (!downloaded) {
                downloaded = true;
                progress.add(Optional.empty());
            }
        }

        void setChecksum(String algorithm, String checksum) {
            this.algorithm = algorithm;
            this.checksum = checksum;
        }

    }

    private abstract class Assets extends Request implements AssetRequest {

        final Map<String, String> assets = new LinkedHashMap<>();

        @Override
        public AssetRequest move(String... paths) {
            return move(Arrays.asList(paths));
        }

        @Override
        public AssetRequest move(Collection<String> paths) {
            paths.forEach(path -> assets.put(path, path));
            return this;
        }

        @Override
        public AssetRequest move(Map<String, String> assets) {
            this.assets.putAll(assets);
            return this;
        }

        @Override
        public AssetRequest moveAs(String source, String destination) {
            assets.put(source, destination);
            return this;
        }

        @Override
        public AssetRequest overwrite() {
            overwrite = true;
            return this;
        }

        @Override
        public AssetRequest verify(String checksum) {
            return verify(AssetMoverHelper.algorithmOf(checksum), checksum);
        }

        @Override
        public AssetRequest verify(String algorithm, String checksum) {
            setChecksum(algorithm, checksum);
            return this;
        }

        @Override
        final boolean isCached() {
            if (!overwrite) {
                assets.values().removeIf(destination -> Files.exists(PACK.resolve(destination)));
            }
            return assets.isEmpty();
        }

    }

    private final class Archive extends Assets {

        private final String type;
        private final List<?> source;
        private final String description;
        private final Callable<String> url;

        Archive(String type, List<?> source, String description, Callable<String> url) {
            this.type = type;
            this.source = source;
            this.description = description;
            this.url = url;
        }

        @Override
        public String toString() {
            return description;
        }

        @Override
        CompletableFuture<?> start() {
            return shared(
                Arrays.asList(source, overwrite, algorithm, checksum),
                () -> AssetMoverHelper.download(
                    url.call(), type, true, overwrite, algorithm, checksum,
                    this::onDownload
                )
            ).thenCompose(file -> async(() -> {
                extract(file, assets, this);
                return null;
            }));
        }

    }

    private final class JavaAssets extends Assets {

        private final String version;
        private final Path minecraft = MinecraftDirectory.current();

        JavaAssets(String version) {
            this.version = version;
        }

        @Override
        public String toString() {
            return "Minecraft " + version;
        }

        @Override
        CompletableFuture<?> start() {
            return versionJson().thenCompose(json -> assetIndex(json).thenCompose(index -> {
                List<CompletableFuture<?>> tasks = new ArrayList<>();
                Map<String, String> fromJar = new LinkedHashMap<>();
                assets.forEach((source, destination) -> {
                    AssetIndex.AssetObject object = index.objects().get(source);
                    if (object == null && source.startsWith("assets/")) {
                        object = index.objects().get(source.substring("assets/".length()));
                    }
                    if (object == null) {
                        fromJar.put(source, destination);
                    } else {
                        AssetIndex.AssetObject found = object;
                        tasks.add(async(() -> {
                            moveObject(found, PACK.resolve(destination));
                            return null;
                        }));
                    }
                });
                if (!fromJar.isEmpty()) {
                    tasks.add(
                        clientJar(json).thenCompose(jar -> async(() -> {
                            extract(jar, fromJar, this);
                            return null;
                        }))
                    );
                }
                return CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0]));
            }));
        }

        private CompletableFuture<VersionJson> versionJson() {
            Path local = minecraft.resolve("versions").resolve(version).resolve(version + ".json");
            if (Files.exists(local)) {
                return shared(Arrays.asList("java", version), () -> AssetMoverHelper.json(local, VersionJson.class));
            }
            return shared(
                Arrays.asList("manifest"),
                () -> AssetMoverHelper.json(MojangEndpoints.VERSION_MANIFEST_V2, "java", VersionManifest.class)
            ).thenCompose(manifest -> shared(Arrays.asList("java", version), () -> {
                VersionManifest.Entry entry = manifest.find(version).orElseThrow(() -> new IOException("Minecraft " + version + " is not in the version manifest"));
                return AssetMoverHelper.json(entry.url(), "java", VersionJson.class);
            }));
        }

        private CompletableFuture<AssetIndex> assetIndex(VersionJson json) {
            AssetIndexInfo info = json.assetIndex();
            Path local = minecraft.resolve("assets").resolve("indexes").resolve(info.id() + ".json");
            return shared(
                Arrays.asList("index", info.id()),
                () -> Files.exists(local)
                    ? AssetMoverHelper.json(local, AssetIndex.class)
                    : AssetMoverHelper.json(info.url(), "java", AssetIndex.class)
            );
        }

        private void moveObject(AssetIndex.AssetObject object, Path destination) throws IOException {
            String hash = object.hash();
            Path local = minecraft.resolve("assets").resolve("objects").resolve(object.path());
            Path file = Files.exists(local) && AssetMoverHelper.matches(local, "SHA-1", hash)
                ? local
                : AssetMoverHelper.download(object.url(), "java", false, false, "SHA-1", hash, this::onDownload);
            AssetMoverHelper.copy(file, destination);
        }

        private CompletableFuture<Path> clientJar(VersionJson json) {
            Download client = json.download(VersionJson.CLIENT);
            String sha1 = client.sha1();
            Path local = minecraft.resolve("versions").resolve(version).resolve(version + ".jar");
            return shared(
                Arrays.asList("client", version),
                () -> Files.exists(local) && AssetMoverHelper.matches(local, "SHA-1", sha1)
                    ? local
                    : AssetMoverHelper.download(client.url(), "java", true, false, "SHA-1", sha1, this::onDownload)
            );
        }

    }

    private final class SingleFile extends Request implements SingleAssetRequest {

        private final String url;
        private final String destination;

        SingleFile(String url, String destination) {
            this.url = url;
            this.destination = destination;
        }

        @Override
        public SingleAssetRequest overwrite() {
            overwrite = true;
            return this;
        }

        @Override
        public SingleAssetRequest verify(String checksum) {
            return verify(AssetMoverHelper.algorithmOf(checksum), checksum);
        }

        @Override
        public SingleAssetRequest verify(String algorithm, String checksum) {
            setChecksum(algorithm, checksum);
            return this;
        }

        @Override
        public String toString() {
            return url;
        }

        @Override
        boolean isCached() {
            return !overwrite && Files.exists(PACK.resolve(destination));
        }

        @Override
        CompletableFuture<?> start() {
            Path to = PACK.resolve(destination);
            return async(() -> {
                Path file = AssetMoverHelper.download(
                    url, "url", false, overwrite, algorithm, checksum, this::onDownload
                );
                AssetMoverHelper.copy(file, to);
                return null;
            });
        }

    }

}
