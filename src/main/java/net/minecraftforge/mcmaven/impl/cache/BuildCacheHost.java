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

/**
 * The build cache host and the token for it, from the environment. It serves the remote cache and mirrors Maven
 * repositories, so Maven downloads from it carry the token. Downloads from any other host never do.
 */
public record BuildCacheHost(URI base, String token) {
    public static final String TOKEN_VARIABLE = "MINECRAFT_BUILD_CACHE_TOKEN";
    public static final String URL_VARIABLE = "MINECRAFT_BUILD_CACHE_URL";
    private static final String DEFAULT_URL = "https://minecraft-build-cache.iamkaf.workers.dev";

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

    /** Downloads {@code url} to {@code target}, sending the token only when {@code host} serves the URL. */
    public static void downloadFile(@Nullable BuildCacheHost host, File target, String url) throws IOException {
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
            if (response.statusCode() != 200)
                throw new IOException("Returned " + response.statusCode() + ": " + url);
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    /** @return The body of {@code url}, or {@code null} if it could not be downloaded; the token goes only to this host */
    public static @Nullable String tryDownloadString(@Nullable BuildCacheHost host, String url) {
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
