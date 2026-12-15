package me.aleksilassila.litematica.printer.testing;

import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CI-only parser regression test for a pinned, licensed schematic corpus.
 * Inert unless launched with -Dlitematica.printer.corpusTest=true.
 * It only parses and reports schematics; it does not place blocks in a world.
 */
public final class SchematicCorpusCiHarness {
    private static final String PROPERTY = "litematica.printer.corpusTest";
    private static final int EXPECTED_FILES = 10;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static boolean completed;

    private SchematicCorpusCiHarness() {
    }

    public static void init() {
        if (!Boolean.getBoolean(PROPERTY) || !REGISTERED.compareAndSet(false, true)) {
            return;
        }

        System.out.println("[SCHEMATIC_CORPUS] HARNESS_ARMED");
        ClientTickEvents.END_CLIENT_TICK.register(SchematicCorpusCiHarness::onClientTick);
    }

    private static void onClientTick(Minecraft client) {
        if (completed) {
            return;
        }

        completed = true;
        run(client);
    }

    private static void run(Minecraft client) {
        Path directory = client.gameDirectory.toPath()
                .resolve("schematics")
                .resolve("corpus");
        List<Path> files;

        try {
            if (!Files.isDirectory(directory)) {
                fail("corpus directory does not exist: " + directory);
                return;
            }

            try (var stream = Files.list(directory)) {
                files = stream
                        .filter(Files::isRegularFile)
                        .filter(SchematicCorpusCiHarness::isSupportedFile)
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .toList();
            }
        } catch (IOException exception) {
            fail("could not enumerate corpus directory: " + exception);
            return;
        }

        List<String> reportEntries = new ArrayList<>();
        int passed = 0;
        int failed = 0;

        for (Path file : files) {
            try {
                LitematicaSchematic schematic = SchematicHolder.getInstance().getOrLoad(file);
                if (schematic == null) {
                    throw new IllegalStateException("Litematica returned null");
                }

                Vec3i size = schematic.getTotalSize();
                if (size == null || size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0) {
                    throw new IllegalStateException("invalid enclosing size: " + size);
                }

                int regions = schematic.getSubRegionCount();
                int blocks = schematic.getMetadata().getTotalBlocks();
                long volume = (long) size.getX() * (long) size.getY() * (long) size.getZ();
                if (regions <= 0) {
                    throw new IllegalStateException("schematic has no regions");
                }
                if (volume <= 0 || volume > 8_000_000L) {
                    throw new IllegalStateException("volume outside CI safety bound: " + volume);
                }
                if (blocks < 0 || blocks > volume) {
                    throw new IllegalStateException("invalid metadata block count: " + blocks);
                }

                for (var entry : schematic.getAreaSizes().entrySet()) {
                    Vec3i regionSize = entry.getValue();
                    if (regionSize == null || regionSize.getX() <= 0
                            || regionSize.getY() <= 0 || regionSize.getZ() <= 0) {
                        throw new IllegalStateException(
                                "invalid region size for " + entry.getKey() + ": " + regionSize);
                    }
                }

                String title = schematic.getMetadata().getName();
                String record = "{"
                        + "\"file\":\"" + json(file.getFileName().toString()) + "\","
                        + "\"title\":\"" + json(title) + "\","
                        + "\"format\":\"" + json(extension(file)) + "\","
                        + "\"regions\":" + regions + ","
                        + "\"size\":[" + size.getX() + "," + size.getY() + "," + size.getZ() + "],"
                        + "\"volume\":" + volume + ","
                        + "\"blocks\":" + blocks + ","
                        + "\"data_version\":" + schematic.getMetadata().getMinecraftDataVersion()
                        + "}";
                reportEntries.add(record);
                passed++;
                System.out.println("[SCHEMATIC_CORPUS] PASS file=" + file.getFileName()
                        + " regions=" + regions
                        + " size=" + size.getX() + "x" + size.getY() + "x" + size.getZ()
                        + " volume=" + volume + " blocks=" + blocks);
            } catch (Throwable throwable) {
                failed++;
                System.out.println("[SCHEMATIC_CORPUS] FAIL file=" + file.getFileName()
                        + " reason=" + throwable);
                reportEntries.add("{\"file\":\"" + json(file.getFileName().toString())
                        + "\",\"error\":\"" + json(throwable.toString()) + "\"}");
            }
        }

        String report = "{\"expected\":" + EXPECTED_FILES
                + ",\"found\":" + files.size()
                + ",\"passed\":" + passed
                + ",\"failed\":" + failed
                + ",\"files\":[" + String.join(",", reportEntries) + "]}";

        try {
            Files.writeString(client.gameDirectory.toPath().resolve("schematic-corpus-report.json"), report);
        } catch (IOException exception) {
            failed++;
            System.out.println("[SCHEMATIC_CORPUS] FAIL could not write report: " + exception);
        }

        if (files.size() == EXPECTED_FILES && passed == EXPECTED_FILES && failed == 0) {
            System.out.println("[SCHEMATIC_CORPUS] PASS total=" + files.size()
                    + " parsed=" + passed + " failed=0");
        } else {
            System.out.println("[SCHEMATIC_CORPUS] FAIL_SUMMARY expected=" + EXPECTED_FILES
                    + " found=" + files.size() + " parsed=" + passed + " failed=" + failed);
        }
    }

    private static boolean isSupportedFile(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".litematic") || name.endsWith(".schem")
                || name.endsWith(".schematic") || name.endsWith(".nbt");
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString();
        int index = name.lastIndexOf('.');
        return index >= 0 ? name.substring(index + 1) : "";
    }

    private static String json(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static void fail(String reason) {
        System.out.println("[SCHEMATIC_CORPUS] FAIL " + reason);
        System.out.println("[SCHEMATIC_CORPUS] FAIL_SUMMARY expected=" + EXPECTED_FILES
                + " found=0 parsed=0 failed=1");
    }
}
