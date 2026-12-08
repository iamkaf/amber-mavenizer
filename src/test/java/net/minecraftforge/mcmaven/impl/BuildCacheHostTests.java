/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl;

import com.sun.net.httpserver.HttpServer;
import net.minecraftforge.mcmaven.impl.cache.BuildCacheHost;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class BuildCacheHostTests {
    @TempDir
    File dir;

    private HttpServer cache;
    private HttpServer other;
    private final List<String> seen = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        this.other = server("other");
        this.cache = server("cache");
        // The cache host redirects one path to the other host, which must not receive the token.
        this.cache.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", url(this.other, "/file"));
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
    }

    private HttpServer server(String name) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // The mirror of a Mojang file, which fails once before it answers.
        server.createContext("/maven/piston-meta.mojang.com/v1/packages/abc/26.1.json", exchange -> {
            synchronized (this.seen) {
                this.seen.add(name + " mirror " + exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.sendResponseHeaders(this.seen.size() == 1 ? 503 : 200, 2);
            }
            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.createContext("/file", exchange -> {
            synchronized (this.seen) {
                this.seen.add(name + ' ' + exchange.getRequestHeaders().getFirst("Authorization"));
            }
            var body = name.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String url(HttpServer server, String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @AfterEach
    void stop() {
        this.cache.stop(0);
        this.other.stop(0);
    }

    private BuildCacheHost host() {
        return new BuildCacheHost(URI.create(url(this.cache, "")), "secret");
    }

    @Test
    public void onlyTheCacheHostReceivesTheToken() throws IOException {
        var host = host();
        var fromCache = new File(this.dir, "cache.jar");
        var fromOther = new File(this.dir, "other.jar");

        BuildCacheHost.downloadFile(host, fromCache, url(this.cache, "/file"));
        BuildCacheHost.downloadFile(host, fromOther, url(this.other, "/file"));
        var hash = BuildCacheHost.tryDownloadString(host, url(this.other, "/file"));

        Assertions.assertEquals("cache", Files.readString(fromCache.toPath()));
        Assertions.assertEquals("other", Files.readString(fromOther.toPath()));
        Assertions.assertEquals("other", hash);
        Assertions.assertEquals(List.of("cache Bearer secret", "other null", "other null"), this.seen);
    }

    @Test
    public void aRedirectFromTheCacheHostIsNotFollowedWithTheToken() {
        Assertions.assertThrows(IOException.class, () -> BuildCacheHost.downloadFile(host(), new File(this.dir, "x.jar"), url(this.cache, "/redirect")));
        Assertions.assertNull(BuildCacheHost.tryDownloadString(host(), url(this.cache, "/redirect")));
        Assertions.assertTrue(this.seen.isEmpty(), "Nothing may reach the other host: " + this.seen);
    }

    @Test
    public void aMissingFileIsNotFound() {
        Assertions.assertThrows(FileNotFoundException.class, () -> BuildCacheHost.downloadFile(host(), new File(this.dir, "x.jar"), url(this.cache, "/missing")));
    }

    @Test
    public void mojangDownloadsGoThroughTheMirrorWithTheToken() throws IOException {
        var host = host();
        Assertions.assertEquals(url(this.cache, "/maven/libraries.minecraft.net/com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar"),
            host.mirror("https://libraries.minecraft.net/com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar"));
        Assertions.assertEquals("https://maven.minecraftforge.net/x.jar", host.mirror("https://maven.minecraftforge.net/x.jar"));

        var json = new File(this.dir, "26.1.json");
        BuildCacheHost.downloadFile(host, json, "https://piston-meta.mojang.com/v1/packages/abc/26.1.json");

        Assertions.assertEquals("{}", Files.readString(json.toPath()));
        Assertions.assertEquals(List.of("cache mirror Bearer secret", "cache mirror Bearer secret"), this.seen, "A 503 is retried");
    }
}
