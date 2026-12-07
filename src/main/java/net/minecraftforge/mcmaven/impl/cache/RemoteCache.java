/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl.cache;

import net.minecraftforge.mcmaven.impl.Mavenizer;
import net.minecraftforge.mcmaven.impl.util.Task;
import net.minecraftforge.mcmaven.impl.util.Util;
import net.minecraftforge.util.hash.HashFunction;

import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static net.minecraftforge.mcmaven.impl.Mavenizer.LOGGER;

/**
 * A shared store for expensive outputs, such as Forge's patched classes, so each one is built once for every
 * machine that holds a token for it.
 *
 * <p>Entries are read from {@code GET <url>/cache/<key>} and never change once written. To write one, the client
 * declares its length, SHA-256, and MD5 with {@code POST <url>/cache/<key>}, and the store answers with a short-lived URL
 * and the headers that upload must carry, or 409 when the entry already exists. A key hashes this tool's own jar
 * with a description of the output, so outputs of different builds of this tool never share an entry. Any error
 * while talking to the store prints one warning, turns the store off for the rest of the run, and builds locally.
 */
public final class RemoteCache {
    public static final String TOKEN_VARIABLE = "MINECRAFT_BUILD_CACHE_TOKEN";
    public static final String URL_VARIABLE = "MINECRAFT_BUILD_CACHE_URL";
    private static final String DEFAULT_URL = "https://minecraft-build-cache.iamkaf.workers.dev";

    private final URI base;
    private final String token;
    private final String tool;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    private boolean disabled;
    private boolean readOnly;

    /**
     * @param base  The store's base URL
     * @param token The bearer token for the store
     * @param tool  What identifies the code that builds the outputs, such as the hash of this tool's jar
     */
    public RemoteCache(URI base, String token, String tool) {
        this.base = base;
        this.token = token;
        this.tool = tool;
    }

    /** @return The store this run's environment names, or {@code null} when it holds no token */
    public static @Nullable RemoteCache fromEnvironment() {
        var token = System.getenv(TOKEN_VARIABLE);
        if (token == null || token.isBlank())
            return null;

        var url = System.getenv(URL_VARIABLE);
        var base = URI.create(url == null || url.isBlank() ? DEFAULT_URL : url);

        // Only a released jar identifies its code. Classes from an IDE or a test could change under the same key.
        File jar;
        try {
            jar = new File(Mavenizer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | SecurityException e) {
            LOGGER.warn("Remote cache disabled: could not locate this tool's jar: " + e);
            return null;
        }
        if (!jar.isFile()) {
            LOGGER.info("Remote cache disabled: not running from a jar");
            return null;
        }

        try {
            return new RemoteCache(base, token, HashFunction.sha256().hash(jar));
        } catch (IOException e) {
            LOGGER.warn("Remote cache disabled: could not hash " + jar + ": " + e);
            return null;
        }
    }

    /** @return The store key for an output described by {@code parts} */
    public String key(String... parts) {
        var description = this.tool + '\n' + String.join("\n", parts);
        return "mavenizer/" + HashFunction.sha256().hash(description.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Wraps a task so its output comes from the store when it holds one, and goes to the store when it is built.
     *
     * @param task  The task that builds the output
     * @param key   The output's key, from {@link #key(String...)}
     * @param local Where to keep the output when it comes from the store
     */
    public Task wrap(Task task, String key, File local) {
        return Task.named(task.name() + "[remote]", () -> {
            if (Mavenizer.ignoreCache() || this.disabled)
                return task.execute();

            if (local.isFile())
                return local;

            try {
                if (this.download(key, local)) {
                    LOGGER.info("Remote cache hit: " + key);
                    return local;
                }
            } catch (IOException | RuntimeException e) {
                this.disable("read " + key, e);
                return task.execute();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                this.disable("read " + key, e);
                return task.execute();
            }

            var built = task.execute();
            if (!this.disabled && !this.readOnly) {
                try {
                    this.upload(key, built);
                } catch (IOException | RuntimeException e) {
                    this.disable("write " + key, e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    this.disable("write " + key, e);
                }
            }
            return built;
        });
    }

    private boolean download(String key, File local) throws IOException, InterruptedException {
        var temp = new File(local.getParentFile(), local.getName() + ".download");
        Files.createDirectories(local.getParentFile().toPath());
        var response = this.http.send(this.request(key).GET().build(), HttpResponse.BodyHandlers.ofFile(temp.toPath()));
        try {
            if (response.statusCode() == 404)
                return false;
            if (response.statusCode() != 200)
                throw new IOException("GET returned " + response.statusCode());
            Files.move(temp.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    /** The store's answer to a write request: where to upload, and the headers its signature covers. */
    private record Upload(String url, Map<String, String> headers) {}

    // HttpClient sets these itself and refuses them; Content-Length comes from the file.
    private static final Set<String> RESTRICTED_HEADERS = Set.of("content-length", "host", "connection", "expect", "upgrade");

    private void upload(String key, File file) throws IOException, InterruptedException {
        // The store signs whichever of these it can verify into the upload, so only these bytes can be stored.
        var declared = "{\"size\":" + Files.size(file.toPath())
            + ",\"sha256\":\"" + HashFunction.sha256().hash(file)
            + "\",\"md5\":\"" + HashFunction.md5().hash(file) + "\"}";
        var response = this.http.send(this.request(key)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(declared))
            .build(), HttpResponse.BodyHandlers.ofString());

        // Tokens for untrusted code, such as pull requests, may read but not write.
        if (response.statusCode() == 403) {
            LOGGER.info("Remote cache is read-only for this token");
            this.readOnly = true;
            return;
        }
        if (response.statusCode() == 409)
            return;
        if (response.statusCode() != 200)
            throw new IOException("POST returned " + response.statusCode());

        var upload = Util.GSON.fromJson(response.body(), Upload.class);
        if (upload == null || upload.url() == null)
            throw new IOException("POST returned no upload URL");

        var put = HttpRequest.newBuilder(URI.create(upload.url())).timeout(Duration.ofMinutes(5));
        if (upload.headers() != null) {
            for (var header : upload.headers().entrySet()) {
                if (!RESTRICTED_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT)))
                    put.header(header.getKey(), header.getValue());
            }
        }
        var uploaded = this.http.send(put.PUT(HttpRequest.BodyPublishers.ofFile(file.toPath())).build(), HttpResponse.BodyHandlers.discarding());
        // 412: another writer stored the same entry between the write request and this upload.
        if (uploaded.statusCode() == 412)
            return;
        if (uploaded.statusCode() / 100 != 2)
            throw new IOException("Upload returned " + uploaded.statusCode());
        LOGGER.info("Remote cache stored: " + key);
    }

    private HttpRequest.Builder request(String key) {
        return HttpRequest.newBuilder(this.base.resolve("/cache/" + key))
            .timeout(Duration.ofMinutes(2))
            .header("Authorization", "Bearer " + this.token);
    }

    private void disable(String action, Exception e) {
        this.disabled = true;
        LOGGER.warn("Remote cache unavailable, building locally (could not " + action + "): " + e);
    }
}
