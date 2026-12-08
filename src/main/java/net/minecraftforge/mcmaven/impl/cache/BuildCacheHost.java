/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl.cache;

import net.minecraftforge.util.download.DownloadUtils;

import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import static net.minecraftforge.mcmaven.impl.Mavenizer.LOGGER;

/**
 * The build cache host and the token for it, from the environment. It serves the remote cache and mirrors Maven
 * repositories and Mojang's download hosts, so downloads from it carry the token. Downloads from any other host never
 * do.
 */
public record BuildCacheHost(URI base, String token) {
    public static final String TOKEN_VARIABLE = "MINECRAFT_BUILD_CACHE_TOKEN";
    public static final String URL_VARIABLE = "MINECRAFT_BUILD_CACHE_URL";
    private static final String DEFAULT_URL = "https://minecraft-build-cache.iamkaf.workers.dev";

    /** This run's host, or {@code null} when the environment holds no token. */
    public static final @Nullable BuildCacheHost ENVIRONMENT = fromEnvironment();

    // A Mojang connect timeout once failed a release, so builds fetch these through the cache host's mirror.
    private static final Set<String> MOJANG_HOSTS = Set.of(
        "piston-meta.mojang.com",
        "launchermeta.mojang.com",
        "piston-data.mojang.com",
        "libraries.minecraft.net",
        "resources.download.minecraft.net"
    );
    private static final int ATTEMPTS = 4;

    // Redirects are not followed, so the token cannot be forwarded to another host.
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();

    /** @return The host this run's environment names, or {@code null} when it holds no token */
    public static @Nullable BuildCacheHost fromEnvironment() {
        var token = System.getenv(TOKEN_VARIABLE);
        if (token == null || token.isBlank())
            return null;
        var url = System.getenv(URL_VARIABLE);
        return new BuildCacheHost(URI.create(url == null || url.isBlank() ? DEFAULT_URL : url), token);
    }

    /** @return Whether {@code url} is on this host, so a request to it may carry the token */
    public boolean serves(URI url) {
        return Objects.equals(this.base.getScheme(), url.getScheme())
            && Objects.equals(this.base.getHost(), url.getHost())
            && this.base.getPort() == url.getPort();
    }

    /** @return {@code url} on this host's mirror when it is on one of Mojang's download hosts, otherwise {@code url} */
    public String mirror(String url) {
        var uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) || !MOJANG_HOSTS.contains(uri.getHost()))
            return url;
        var base = this.base.toString();
        return (base.endsWith("/") ? base : base + '/') + "maven/" + uri.getHost() + uri.getRawPath();
    }

    /**
     * Downloads {@code url} to {@code target}, through {@code host}'s mirror for Mojang's hosts, and sends the token only
     * when {@code host} serves the URL. Failures other than 404 are retried. If the mirror itself fails, Mojang is asked
     * directly.
     */
    public static void downloadFile(@Nullable BuildCacheHost host, File target, String url) throws IOException {
        var mirrored = host == null ? url : host.mirror(url);
        try {
            retrying(() -> downloadOnce(host, target, mirrored));
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            if (mirrored.equals(url))
                throw e;
            LOGGER.warn("Build cache could not serve " + url + ", downloading it directly: " + e);
            retrying(() -> DownloadUtils.downloadFile(target, url));
        }
    }

    private interface Download {
        void run() throws IOException;
    }

    private static void retrying(Download download) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                download.run();
                return;
            } catch (FileNotFoundException | StatusException e) {
                throw e;
            } catch (IOException e) {
                if (attempt == ATTEMPTS)
                    throw e;
                // 1, 2, then 4 seconds.
                var delay = 1000L << (attempt - 1);
                LOGGER.warn("Download failed, retrying in " + delay / 1000 + "s: " + e);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** An answer that retrying cannot change. */
    private static final class StatusException extends IOException {
        StatusException(String message) {
            super(message);
        }
    }

    private static void downloadOnce(@Nullable BuildCacheHost host, File target, String url) throws IOException {
        if (host == null || !host.serves(URI.create(url))) {
            DownloadUtils.downloadFile(target, url);
            return;
        }

        var temp = new File(target.getAbsolutePath() + ".download");
        Files.createDirectories(temp.getAbsoluteFile().getParentFile().toPath());
        try {
            var response = host.send(url, HttpResponse.BodyHandlers.ofFile(temp.toPath()));
            if (response.statusCode() == 404)
                throw new FileNotFoundException("Returned 404: " + url);
            var status = response.statusCode();
            if (status >= 500 || status == 429)
                throw new IOException("Returned " + status + ": " + url);
            if (status != 200)
                throw new StatusException("Returned " + status + ": " + url);
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    /** @return The body of {@code url}, or {@code null} if it could not be downloaded; the token goes only to this host */
    public static @Nullable String tryDownloadString(@Nullable BuildCacheHost host, String url) {
        if (host != null)
            url = host.mirror(url);
        if (host == null || !host.serves(URI.create(url)))
            return DownloadUtils.tryDownloadString(url);

        try {
            var response = host.send(url, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? response.body() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private <T> HttpResponse<T> send(String url, HttpResponse.BodyHandler<T> body) throws IOException {
        var request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMinutes(5))
            .header("Authorization", "Bearer " + this.token)
            .build();
        try {
            return HTTP.send(request, body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + url, e);
        }
    }
}
