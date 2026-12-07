/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl.repo.forge;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class BinaryPatchTaskTests {
    @TempDir
    File dir;

    @Test
    public void patchedClassesWinThenForgeThenClean() throws IOException {
        var patched = jar("patched.jar", Map.of("a/Patched.class", "patched"));
        var universal = jar("universal.jar", Map.of(
            "a/Patched.class", "universal",
            "net/minecraftforge/Forge.class", "forge",
            "META-INF/mods.toml", "resource"));
        var clean = jar("clean.jar", Map.of(
            "a/Patched.class", "clean",
            "net/minecraftforge/Forge.class", "clean",
            "a/Untouched.class", "clean"));

        var merged = BinaryPatchTask.merge(new File(dir, "merged.jar"), patched, universal, clean);

        Assertions.assertEquals(Map.of(
            "a/Patched.class", "patched",
            "a/Untouched.class", "clean",
            "net/minecraftforge/Forge.class", "forge"
        ), read(merged), "Resources are injected later, so only classes are merged");
    }

    @Test
    public void aPatchSetWithoutInnerClassesIsIncomplete() throws IOException {
        Assertions.assertTrue(BinaryPatchTask.hasInnerClasses(jar("inner.jar", Map.of("a/Outer.class", "", "a/Outer$Inner.class", ""))));
        Assertions.assertFalse(BinaryPatchTask.hasInnerClasses(jar("outer.jar", Map.of("a/Outer.class", "", "a/$data.txt", ""))));
    }

    private File jar(String name, Map<String, String> entries) throws IOException {
        var file = new File(dir, name);
        try (var out = new ZipOutputStream(new FileOutputStream(file))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return file;
    }

    private static Map<String, String> read(File jar) throws IOException {
        var ret = new LinkedHashMap<String, String>();
        try (var zip = new ZipFile(jar)) {
            for (var entry : java.util.Collections.list(zip.entries()))
                ret.put(entry.getName(), new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
        }
        return ret;
    }
}
