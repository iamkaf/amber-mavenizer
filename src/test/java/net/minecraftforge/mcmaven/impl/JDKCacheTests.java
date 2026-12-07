/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl;

import net.minecraftforge.mcmaven.impl.cache.BuildCacheHost;
import net.minecraftforge.mcmaven.impl.cache.JDKCache;
import net.minecraftforge.mcmaven.impl.cache.RemoteCache;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;

public class JDKCacheTests {
    @TempDir
    File dir;

    private File jdk(String name, String implementor, String version) throws IOException {
        var home = new File(this.dir, name);
        Files.createDirectories(home.toPath());
        Files.writeString(new File(home, "release").toPath(), "IMPLEMENTOR=\"" + implementor + "\"\nJAVA_VERSION=\"" + version + "\"\n");
        return home;
    }

    @Test
    public void twoJdkVendorsGiveTwoRecompileKeys() throws IOException {
        var remote = new RemoteCache(new BuildCacheHost(URI.create("http://127.0.0.1"), "secret"), "tool");
        var temurin = JDKCache.describe(21, jdk("temurin", "Eclipse Adoptium", "21.0.11"));
        var zulu = JDKCache.describe(21, jdk("zulu", "Azul Systems, Inc.", "21.0.11"));

        Assertions.assertEquals("21 Eclipse Adoptium", temurin);
        Assertions.assertNotEquals(
            remote.key("forge-classes", "net.minecraftforge:forge:1.21.11-61.0.0", "official-1.21.11", "jdk " + temurin),
            remote.key("forge-classes", "net.minecraftforge:forge:1.21.11-61.0.0", "official-1.21.11", "jdk " + zulu));
    }

    @Test
    public void patchReleasesShareAName() throws IOException {
        Assertions.assertEquals(
            JDKCache.describe(21, jdk("old", "Eclipse Adoptium", "21.0.3")),
            JDKCache.describe(21, jdk("new", "Eclipse Adoptium", "21.0.11")));
    }
}
