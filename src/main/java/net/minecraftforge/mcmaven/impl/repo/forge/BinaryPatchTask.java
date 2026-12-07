/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl.repo.forge;

import net.minecraftforge.mcmaven.impl.Mavenizer;
import net.minecraftforge.mcmaven.impl.cache.Cache;
import net.minecraftforge.mcmaven.impl.cache.MavenCache;
import net.minecraftforge.mcmaven.impl.mappings.ResolvedMappings;
import net.minecraftforge.mcmaven.impl.repo.mcpconfig.MCPConfigRepo;
import net.minecraftforge.mcmaven.impl.util.Artifact;
import net.minecraftforge.mcmaven.impl.util.Constants;
import net.minecraftforge.mcmaven.impl.util.ProcessUtils;
import net.minecraftforge.mcmaven.impl.util.Task;
import net.minecraftforge.mcmaven.impl.util.Util;
import net.minecraftforge.util.file.FileUtils;

import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static net.minecraftforge.mcmaven.impl.Mavenizer.LOGGER;

/**
 * Builds Forge's patched Minecraft classes from the binary patches in userdev, instead of decompiling,
 * patching the sources, and recompiling them.
 *
 * <p>The patches turn MCP's clean jar, the decompiler's input, into the classes Forge compiled. Every patch
 * carries the checksum of the class it applies to, so they only apply to that exact jar. Forge's own classes
 * come from its universal jar, which uses the same names. The access transformers and side stripper then
 * run as they do before decompiling, and obfuscated versions are renamed to the requested mappings.
 *
 * <p>A patch set with no inner classes cannot be complete, because Forge patches inner classes on every
 * version. Forge 1.21.11-61.2.0's userdev ships such a set, so that version falls back to recompiling.
 */
final class BinaryPatchTask {
    private BinaryPatchTask() {}

    /** @return The patched classes, or {@code null} when this patcher has no binary patches to use */
    static @Nullable Task create(File build, Cache cache, Patcher patcher, ResolvedMappings mappings, Task recompile) {
        var config = patcher.config;
        if (config.binpatches == null || config.binpatcher == null || config.universal == null
            || config.hasParent() || config.inject != null || config.universalFilters != null)
            return null;

        var patches = patcher.extractData("binpatches", config.binpatches);
        var dir = new File(mappings.getFolder(build), "binary");
        return Task.named("binaryPatch[" + patcher.getName() + "][" + mappings + ']',
            Task.deps(patches),
            () -> execute(dir, cache, patcher, mappings, patches.execute(), recompile)
        );
    }

    private static File execute(File dir, Cache cache, Patcher patcher, ResolvedMappings mappings, File patches, Task recompile) {
        var clean = patcher.getMCPSide().getTasks().getPreDecompile().execute();

        var patched = applyPatches(dir, cache, patcher, clean, patches);
        if (!hasInnerClasses(patched)) {
            LOGGER.info("Binary patches for " + patcher.getArtifact() + " patch no inner classes, recompiling instead");
            return recompile.execute();
        }

        var universal = cache.maven().download(Artifact.from(patcher.config.universal));
        var merged = merge(new File(dir, "merged.jar"), patched, universal, clean);

        var ats = patcher.getAccessTransformer();
        var accessible = ats == null ? merged : Patcher.modifyAccess(dir, Task.named("merged", () -> merged), ats, cache);

        var sass = patcher.getSideStripper();
        var stripped = sass == null ? accessible : Patcher.stripSides(dir, Task.named("accessible", () -> accessible), sass, cache);

        // Unobfuscated versions already use official names, and SRG needs no renaming.
        if (!patcher.isObfuscated() || "srg".equals(mappings.channel()))
            return stripped;

        return rename(dir, cache, stripped, mappings.getMapped2Srg().execute());
    }

    private static File applyPatches(File dir, Cache cache, Patcher patcher, File clean, File patches) {
        var function = patcher.config.binpatcher;
        var output = new File(dir, "binpatched.jar");
        var log = new File(dir, "binpatched.log");

        var maven = function.repo == null ? cache.maven() : new MavenCache("mcp-tools", function.repo, cache.root());
        var tool = maven.download(Artifact.from(function.version));

        var hash = Util.cache(output)
            .add("tool", tool)
            .add("clean", clean)
            .add("patches", patches)
            .add("args", String.join(" ", function.getArgs()));

        if (Mavenizer.checkCache(output, hash))
            return output;

        var args = new ArrayList<String>();
        for (var arg : function.getArgs()) {
            args.add(switch (arg) {
                case "{clean}" -> clean.getAbsolutePath();
                case "{output}" -> output.getAbsolutePath();
                case "{patch}" -> patches.getAbsolutePath();
                default -> arg;
            });
        }

        var java = function.getJavaVersion(patcher.getMCP().getConfig());
        File jdk;
        try {
            jdk = cache.jdks().get(java);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to find JDK for version " + java, e);
        }

        FileUtils.ensureParent(output);
        var ret = ProcessUtils.runJar(jdk, dir, log, tool, function.getJvmArgs(), args);
        if (ret.exitCode != 0)
            throw new IllegalStateException("Failed to apply binary patches (exit code " + ret.exitCode + "), See log: " + log.getAbsolutePath());

        hash.save();
        return output;
    }

    static boolean hasInnerClasses(File jar) {
        try (var zip = new ZipFile(jar)) {
            return zip.stream().anyMatch(e -> e.getName().endsWith(".class") && e.getName().indexOf('$') >= 0);
        } catch (IOException e) {
            return Util.sneak(e);
        }
    }

    /** Takes the patched classes first, then Forge's classes, then every class the patches left alone. */
    static File merge(File output, File patched, File universal, File clean) {
        var hash = Util.cache(output)
            .add("patched", patched)
            .add("universal", universal)
            .add("clean", clean);

        if (Mavenizer.checkCache(output, hash))
            return output;

        FileUtils.ensureParent(output);
        var seen = new HashSet<String>();
        try (var out = new ZipOutputStream(new FileOutputStream(output))) {
            for (var input : List.of(patched, universal, clean)) {
                try (var zip = new ZipFile(input)) {
                    var entries = Collections.list(zip.entries());
                    entries.sort((a, b) -> a.getName().compareTo(b.getName()));
                    for (var entry : entries) {
                        var name = entry.getName();
                        if (!name.endsWith(".class") || !seen.add(name))
                            continue;
                        var copy = new ZipEntry(name);
                        copy.setTime(0);
                        out.putNextEntry(copy);
                        try (var is = zip.getInputStream(entry)) {
                            is.transferTo(out);
                        }
                        out.closeEntry();
                    }
                }
            }
        } catch (IOException e) {
            return Util.sneak(e);
        }

        hash.save();
        return output;
    }

    private static File rename(File dir, Cache cache, File input, File mappedToSrg) {
        var tool = cache.maven().download(Constants.RENAMER);
        var output = new File(dir, "renamed.jar");
        var log = new File(dir, "renamed.log");

        var hash = Util.cache(output)
            .add("tool", tool)
            .add("input", input)
            .add("mappings", mappedToSrg);

        if (Mavenizer.checkCache(output, hash))
            return output;

        // The mappings go from the requested names to SRG, so reverse them.
        var args = List.of(
            "--input", input.getAbsolutePath(),
            "--output", output.getAbsolutePath(),
            "--map", mappedToSrg.getAbsolutePath(),
            "--reverse",
            "--ann-fix",
            "--record-fix",
            "--src-fix"
        );

        File jdk;
        try {
            jdk = cache.jdks().get(Constants.RENAMER_JAVA_VERSION);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to find JDK for version " + Constants.RENAMER_JAVA_VERSION, e);
        }

        var ret = ProcessUtils.runJar(jdk, dir, log, tool, Collections.emptyList(), args);
        if (ret.exitCode != 0)
            throw new IllegalStateException("Failed to rename binary patched jar, See log: " + log.getAbsolutePath());

        hash.save();
        return output;
    }
}
