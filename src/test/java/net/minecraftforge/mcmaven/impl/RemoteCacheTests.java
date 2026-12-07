/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl;

import com.sun.net.httpserver.HttpServer;
import net.minecraftforge.mcmaven.impl.cache.BuildCacheHost;
import net.minecraftforge.mcmaven.impl.cache.RemoteCache;
import net.minecraftforge.mcmaven.impl.util.Task;
import net.minecraftforge.util.hash.HashFunction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class RemoteCacheTests {
    @TempDir
    File dir;

    private HttpServer server;
    private final Map<String, byte[]> stored = new ConcurrentHashMap<>();
    private final List<String> requests = new ArrayList<>();
    private final Map<String, String> declared = new ConcurrentHashMap<>();
    private int putStatus = 201;
    private int getStatus = 0;

    // Another host, which must never see a request from the store client.
    private HttpServer other;

    @BeforeEach
    void start() throws IOException {
        this.other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.other.createContext("/", exchange -> {
            this.record("OTHER " + exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        this.other.start();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/cache/", exchange -> {
            var key = exchange.getRequestURI().getPath().substring("/cache/".length());
            this.record(exchange.getRequestMethod() + ' ' + key + ' ' + exchange.getRequestHeaders().getFirst("Authorization"));
            if ("POST".equals(exchange.getRequestMethod())) {
                var declared = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (this.putStatus == 403) {
                    exchange.sendResponseHeaders(403, -1);
                } else if (this.stored.containsKey(key)) {
                    exchange.sendResponseHeaders(409, -1);
                } else {
                    this.declared.put(key, declared);
                    var grant = ("{\"url\":\"http://127.0.0.1:" + this.server.getAddress().getPort() + "/upload/" + key
                        + "\",\"headers\":{\"If-None-Match\":\"*\",\"Content-Length\":\"0\"}}").getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, grant.length);
                    exchange.getResponseBody().write(grant);
                }
            } else if (this.getStatus == 302) {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + this.other.getAddress().getPort() + "/elsewhere");
                exchange.sendResponseHeaders(302, -1);
            } else if (this.getStatus != 0) {
                exchange.sendResponseHeaders(this.getStatus, -1);
            } else {
                var body = this.stored.get(key);
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
            exchange.close();
        });
        // Stands in for the presigned storage URL: no bearer token, only the signed headers.
        this.server.createContext("/upload/", exchange -> {
            var key = exchange.getRequestURI().getPath().substring("/upload/".length());
            this.record("PUT " + key + ' ' + exchange.getRequestHeaders().getFirst("Authorization") + ' ' + exchange.getRequestHeaders().getFirst("If-None-Match"));
            var body = exchange.getRequestBody().readAllBytes();
            if (this.putStatus / 100 == 2)
                this.stored.putIfAbsent(key, body);
            exchange.sendResponseHeaders(this.putStatus, -1);
            exchange.close();
        });
        this.server.start();
    }

    private void record(String request) {
        synchronized (this.requests) {
            this.requests.add(request);
        }
    }

    @AfterEach
    void stop() {
        this.other.stop(0);
        this.server.stop(0);
    }

    private RemoteCache cache(String tool) {
        return new RemoteCache(new BuildCacheHost(URI.create("http://127.0.0.1:" + this.server.getAddress().getPort()), "secret"), tool);
    }

    private Task build(String content, AtomicInteger runs) {
        return Task.named("build", () -> {
            runs.incrementAndGet();
            var file = new File(this.dir, "built-" + runs.get() + ".jar");
            Files.writeString(file.toPath(), content);
            return file;
        });
    }

    @Test
    public void keysSeparateBuildsOfTheToolAndOutputs() {
        var key = cache("tool-a").key("forge-classes", "net.minecraftforge:forge:1.20.2-48.1.0", "official-1.20.2");
        Assertions.assertTrue(key.matches("mavenizer/[0-9a-f]{64}"), key);
        Assertions.assertEquals(key, cache("tool-a").key("forge-classes", "net.minecraftforge:forge:1.20.2-48.1.0", "official-1.20.2"));
        Assertions.assertNotEquals(key, cache("tool-b").key("forge-classes", "net.minecraftforge:forge:1.20.2-48.1.0", "official-1.20.2"));
        Assertions.assertNotEquals(key, cache("tool-a").key("forge-sources", "net.minecraftforge:forge:1.20.2-48.1.0", "official-1.20.2"));
        Assertions.assertNotEquals(key, cache("tool-a").key("forge-classes", "net.minecraftforge:forge:1.20.2-48.1.0", "parchment-2023.09.03-1.20.2"));
    }

    @Test
    public void aMissBuildsAndUploadsThenAnotherMachineDownloads() throws IOException {
        var remote = cache("tool");
        var key = remote.key("forge-classes");
        var runs = new AtomicInteger();

        var built = remote.wrap(build("classes", runs), key, new File(this.dir, "first/out.jar")).execute();
        Assertions.assertEquals(1, runs.get());
        Assertions.assertEquals("classes", Files.readString(built.toPath()));
        Assertions.assertArrayEquals("classes".getBytes(StandardCharsets.UTF_8), this.stored.get(key));
        Assertions.assertEquals("{\"size\":7,\"sha256\":\"" + HashFunction.sha256().hash("classes") + "\",\"md5\":\"" + HashFunction.md5().hash("classes") + "\"}", this.declared.get(key));

        var other = new AtomicInteger();
        var fetched = cache("tool").wrap(build("other", other), key, new File(this.dir, "second/out.jar")).execute();
        Assertions.assertEquals(0, other.get(), "A hit must not build");
        Assertions.assertEquals("classes", Files.readString(fetched.toPath()));
        Assertions.assertEquals(List.of(
            "GET " + key + " Bearer secret",
            "POST " + key + " Bearer secret",
            "PUT " + key + " null *",
            "GET " + key + " Bearer secret"
        ), this.requests);
    }

    @Test
    public void anEntryStoredByAnotherWriterIsNotUploaded() {
        this.getStatus = 404;
        var remote = cache("tool");
        var key = remote.key("forge-classes");
        this.stored.put(key, "theirs".getBytes(StandardCharsets.UTF_8));

        remote.wrap(build("ours", new AtomicInteger()), key, new File(this.dir, "out.jar")).execute();

        Assertions.assertEquals(List.of("GET " + key + " Bearer secret", "POST " + key + " Bearer secret"), this.requests);
        Assertions.assertArrayEquals("theirs".getBytes(StandardCharsets.UTF_8), this.stored.get(key));
    }

    @Test
    public void aReadOnlyTokenKeepsReading() throws IOException {
        this.putStatus = 403;
        var remote = cache("tool");
        var runs = new AtomicInteger();

        remote.wrap(build("a", runs), remote.key("a"), new File(this.dir, "a.jar")).execute();
        this.stored.put(remote.key("b"), "stored".getBytes(StandardCharsets.UTF_8));
        var fetched = remote.wrap(build("b", runs), remote.key("b"), new File(this.dir, "b.jar")).execute();

        Assertions.assertEquals(1, runs.get());
        Assertions.assertEquals("stored", Files.readString(fetched.toPath()));
    }

    @Test
    public void anUnreachableStoreBuildsLocally() throws IOException {
        var remote = cache("tool");
        this.server.stop(0);
        var runs = new AtomicInteger();

        var first = remote.wrap(build("one", runs), remote.key("one"), new File(this.dir, "one.jar")).execute();
        var second = remote.wrap(build("two", runs), remote.key("two"), new File(this.dir, "two.jar")).execute();

        Assertions.assertEquals(2, runs.get());
        Assertions.assertEquals("one", Files.readString(first.toPath()));
        Assertions.assertEquals("two", Files.readString(second.toPath()));
    }

    @Test
    public void aServerErrorBuildsLocallyAndTheStoreIsNotAskedAgain() throws IOException {
        this.getStatus = 500;
        var remote = cache("tool");
        var runs = new AtomicInteger();

        var first = remote.wrap(build("one", runs), remote.key("one"), new File(this.dir, "one.jar")).execute();
        var second = remote.wrap(build("two", runs), remote.key("two"), new File(this.dir, "two.jar")).execute();

        Assertions.assertEquals(2, runs.get());
        Assertions.assertEquals("one", Files.readString(first.toPath()));
        Assertions.assertEquals("two", Files.readString(second.toPath()));
        Assertions.assertEquals(1, this.requests.size(), "Only the first output asks the store");
    }

    @Test
    public void aRedirectFromTheStoreIsNotFollowed() throws IOException {
        this.getStatus = 302;
        var remote = cache("tool");
        var runs = new AtomicInteger();

        var built = remote.wrap(build("built", runs), remote.key("one"), new File(this.dir, "one.jar")).execute();

        Assertions.assertEquals(1, runs.get());
        Assertions.assertEquals("built", Files.readString(built.toPath()));
        Assertions.assertEquals(List.of("GET " + remote.key("one") + " Bearer secret"), this.requests);
    }
}
