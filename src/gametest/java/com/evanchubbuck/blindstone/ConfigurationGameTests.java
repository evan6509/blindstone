package com.evanchubbuck.blindstone;

import com.evanchubbuck.blindstone.config.BlindstoneConfig;
import com.evanchubbuck.blindstone.config.ConfigCodec;
import com.evanchubbuck.blindstone.config.ConfigManager;
import com.evanchubbuck.blindstone.diagnostics.BlindstoneDiagnostics;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** Real server-thread configuration lifecycle tests; diagnostics remain aggregate-only. */
public final class ConfigurationGameTests {
    @GameTest
    public void defaultCommonOreTagResolvesActualRegistryMembers(GameTestHelper helper) {
        var common=new BlindstoneConfig.Ore(true,256,2,List.of("#c:ores")).resolve();
        var defaults=BlindstoneConfig.Ore.defaults().resolve();
        helper.assertTrue(!common.targets().isEmpty(),"Pinned Fabric common ore tag must resolve");
        helper.assertTrue(common.targets().contains(net.minecraft.world.level.block.Blocks.DIAMOND_ORE),"Common tag contains actual diamond ore");
        helper.assertTrue(defaults.targets().containsAll(common.targets()),"Defaults include every resolved common ore member");
        helper.succeed();
    }

    @GameTest
    public void oreRulesExpandTagsAndApplyExclusionsStrictly(GameTestHelper helper) {
        String json = ConfigCodec.encode(BlindstoneConfig.defaults());
        var root = JsonParser.parseString(json).getAsJsonObject();
        var ore = new com.google.gson.JsonObject();
        ore.addProperty("enabled", true); ore.addProperty("maxBlockHeight", 256);
        ore.addProperty("updateRadius", 2);
        var rules = new com.google.gson.JsonArray(); rules.add("#minecraft:diamond_ores");
        rules.add("!minecraft:deepslate_diamond_ore"); ore.add("targets", rules);
        root.add("ore", ore);
        var policy = ConfigCodec.decode(root.toString()).forWorldBounds(-64, 320).policy();
        var chunk = new net.minecraft.world.level.chunk.LevelChunk(helper.getLevel(), new net.minecraft.world.level.ChunkPos(0, 0));
        chunk.getSection(chunk.getSectionIndex(160)).setBlockState(8, 0, 8, net.minecraft.world.level.block.Blocks.DIAMOND_ORE.defaultBlockState());
        chunk.getSection(chunk.getSectionIndex(160)).setBlockState(9, 0, 8, net.minecraft.world.level.block.Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState());
        helper.assertTrue(policy.protects(chunk, 8, 160, 8), "Tag expansion must include diamond ore");
        helper.assertTrue(!policy.protects(chunk, 9, 160, 8), "Left-to-right exclusion must remove deepslate ore");
        for (String invalid : List.of("missing:ore", "#missing:ores", "diamond_ore", "!", "minecraft:air")) {
            rules.set(0, new com.google.gson.JsonPrimitive(invalid));
            fails(helper, () -> ConfigCodec.decode(root.toString()).forWorldBounds(-64, 320), IllegalArgumentException.class);
        }
        helper.succeed();
    }

    @GameTest
    public void legacyDefaultCutoffMigratesWithoutLosingUnrelatedSettings(GameTestHelper helper) {
        var legacy = JsonParser.parseString(ConfigCodec.encode(BlindstoneConfig.defaults())).getAsJsonObject();
        legacy.addProperty("schemaVersion", 1);
        legacy.addProperty("protectedMaxY", 64);
        legacy.addProperty("revealRangeBlocks", 8);
        legacy.getAsJsonObject("budgets").addProperty("maxViewers", 48);
        var migrated = ConfigCodec.decode(legacy.toString());
        var effective = migrated.forWorldBounds(helper.getLevel().getMinY(), helper.getLevel().getMaxY() + 1);
        helper.assertTrue(effective.policy().protects(192), "Legacy default must migrate to protect mountain interiors at Y=192");
        helper.assertTrue(migrated.revealRangeBlocks() == 8, "Migration must preserve an unrelated customized reveal range");
        helper.assertTrue(migrated.budgets().maxViewers() == 48, "Migration preserves unrelated budgets");
        legacy.addProperty("protectedMaxY", 128);
        var custom = ConfigCodec.decode(legacy.toString());
        helper.assertTrue(custom.protectedMaxY() == 128 && custom.schemaVersion() == 2,
                "Intentional custom caps migrate without being raised");
        helper.succeed();
    }

    @GameTest
    public void configurationRoundTripsAndUsesActualWorldMinimum(GameTestHelper helper) {
        var defaults = BlindstoneConfig.defaults();
        helper.assertTrue(ConfigCodec.decode(ConfigCodec.encode(defaults)).equals(defaults), "All defaults must round-trip exactly");
        var effective = defaults.forWorldBounds(helper.getLevel().getMinY(), helper.getLevel().getMinY() + helper.getLevel().getHeight());
        helper.assertTrue(effective.policy().minY() == helper.getLevel().getMinY() && effective.policy().maxY() == 320,
                "Protection must use the actual world minimum and exclusive configured mountain cap");
        var mutable = new ArrayList<>(List.of(BlindstoneConfig.OVERWORLD));
        var config = new BlindstoneConfig(1, mutable, 64, true, true, "preserve_audible", defaults.replacements(), 8, 1, 0.0625, defaults.budgets());
        mutable.clear();
        helper.assertTrue(config.dimensions().equals(List.of(BlindstoneConfig.OVERWORLD)), "Mutable dimension inputs must not escape");
        fails(helper, () -> config.dimensions().clear(), UnsupportedOperationException.class);
        helper.succeed();
    }

    @GameTest
    public void strictConfigurationRejectsUnknownMissingDuplicateAndMistypedFields(GameTestHelper helper) {
        String json = ConfigCodec.encode(BlindstoneConfig.defaults());
        fails(helper, () -> ConfigCodec.decode(json.replace("\"schemaVersion\": 2", "\"schemaVersion\": 2, \"fallback\": true")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"schemaVersion\": 2,", "")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"schemaVersion\": 2", "\"schemaVersion\": 2, \"schemaVersion\": 2")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"maxViewers\": 128", "\"maxViewers\": 128, \"maxViewers\": 128")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"refreshIntervalTicks\": 1", "\"refreshIntervalTicks\": 2.5")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"concealAir\": true", "\"concealAir\": \"true\"")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json + " {}"), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode("/* not JSON */" + json), IllegalArgumentException.class);
        helper.succeed();
    }

    @GameTest
    public void invalidProtectionAndReplacementChoicesCannotRelaxConcealment(GameTestHelper helper) {
        String json = ConfigCodec.encode(BlindstoneConfig.defaults());
        fails(helper, () -> ConfigCodec.decode(json.replace("minecraft:overworld", "minecraft:the_nether")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"protectedMaxY\": 320", "\"protectedMaxY\": 63")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"concealAir\": true", "\"concealAir\": false")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("minecraft:stone", "minecraft:glowstone")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("minecraft:deepslate", "minecraft:chest")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("minecraft:stone", "unknown:block")), IllegalArgumentException.class);
        fails(helper, () -> ConfigCodec.decode(json.replace("\"maxMaskBytes\": 67108864", "\"maxMaskBytes\": 1024")).forWorldBounds(-64, 320), IllegalArgumentException.class);
        fails(helper, () -> BlindstoneConfig.defaults().forWorldBounds(320, 384), IllegalArgumentException.class);
        fails(helper, () -> BlindstoneConfig.defaults().forWorldBounds(-64, 48), IllegalArgumentException.class);
        helper.succeed();
    }

    @GameTest
    public void boundedConfigurationRejectsImpossibleAndUnboundedWork(GameTestHelper helper) {
        String json = ConfigCodec.encode(BlindstoneConfig.defaults());
        var exact = ConfigCodec.decode(json.replace("\"maxSnapshotBlocksPerJob\": 262144", "\"maxSnapshotBlocksPerJob\": 42875"));
        helper.assertTrue(exact.budgets().maxSnapshotBlocksPerJob() == 42875, "Exact range-16 snapshot budget must fit");
        for (String invalid : List.of(
                json.replace("\"maxSnapshotBlocksPerJob\": 262144", "\"maxSnapshotBlocksPerJob\": 4096"),
                json.replace("\"maxSnapshotBlocksPerJob\": 262144", "\"maxSnapshotBlocksPerJob\": 42874"),
                json.replace("\"maxViewers\": 128", "\"maxViewers\": 0"),
                json.replace("\"maxQueuedChunksPerViewer\": 128", "\"maxQueuedChunksPerViewer\": 1025"),
                json.replace("\"maxGeometryChecksPerTickGlobal\": 262144", "\"maxGeometryChecksPerTickGlobal\": 8191"),
                json.replace("\"movementDeliveryDeadlineTicks\": 20", "\"movementDeliveryDeadlineTicks\": 0"),
                json.replace("\"movementSafetyRadiusBlocks\": 0.0625", "\"movementSafetyRadiusBlocks\": 3.0"),
                json.replace("\"maxWorkNanosPerTick\": " + BlindstoneConfig.defaults().budgets().maxWorkNanosPerTick(), "\"maxWorkNanosPerTick\": 999999999999999999999999"))) {
            fails(helper, () -> ConfigCodec.decode(invalid), IllegalArgumentException.class);
        }
        helper.succeed();
    }

    @GameTest
    public void configurationReloadValidatesBeforeInvalidationAndPublishesAfterIt(GameTestHelper helper) throws Exception {
        Path directory = Files.createTempDirectory("blindstone-config-test-");
        Path file = directory.resolve("blindstone.json");
        try {
            var manager = new ConfigManager(file);
            var original = manager.loadInitial(helper.getLevel());
            helper.assertTrue(Files.exists(file) && manager.generation() == 1, "Initial configuration must create a complete defaults file");
            String defaults = Files.readString(file);
            Files.writeString(file, defaults.replace("\"concealAir\": true", "\"concealAir\": false"));
            boolean[] invalidated = {false};
            fails(helper, () -> manager.reload(helper.getLevel(), candidate -> invalidated[0] = true), IllegalArgumentException.class);
            helper.assertTrue(!invalidated[0] && manager.current() == original && manager.generation() == 1,
                    "Invalid reload must retain current configuration without invalidating active work");
            Files.writeString(file, defaults.replace("\"maxSnapshotBlocksPerJob\": 262144", "\"maxSnapshotBlocksPerJob\": 4096"));
            fails(helper, () -> manager.reload(helper.getLevel(), candidate -> invalidated[0] = true), IllegalArgumentException.class);
            helper.assertTrue(!invalidated[0] && manager.current() == original && manager.generation() == 1,
                    "A range/budget mismatch must be rejected before invalidation");
            var tooSmall = JsonParser.parseString(defaults).getAsJsonObject();
            tooSmall.addProperty("protectedMaxY", 64);
            tooSmall.getAsJsonObject("budgets").addProperty("maxMaskBytes", 8192);
            Files.writeString(file, tooSmall.toString());
            fails(helper, () -> new ConfigManager(file).loadInitial(helper.getLevel()), IllegalArgumentException.class);
            fails(helper, () -> manager.reload(helper.getLevel(), candidate -> invalidated[0] = true), IllegalArgumentException.class);
            helper.assertTrue(!invalidated[0] && manager.current() == original, "Nether mask minimum checked before publication");
            Files.writeString(file, defaults.replace("\"protectedMaxY\": 320", "\"protectedMaxY\": 48"));
            var replacement = manager.reload(helper.getLevel(), candidate -> {
                helper.assertTrue(manager.current() == original && candidate.policy().maxY() == 48,
                        "Stale work must invalidate before a fully validated replacement is published");
                invalidated[0] = true;
            });
            helper.assertTrue(invalidated[0] && replacement == manager.current() && manager.generation() == 2,
                    "Complete valid replacement must publish once");
            fails(helper, () -> manager.reload(helper.getLevel(), candidate -> { throw new IllegalStateException("invalidation failed"); }), IllegalStateException.class);
            helper.assertTrue(manager.current() == replacement && manager.generation() == 2,
                    "Failure to invalidate must retain the last published configuration");
            try (var paths = Files.list(directory)) {
                helper.assertTrue(paths.count() == 1, "Atomic defaults creation must clean temporary files");
            }
        } finally { Files.deleteIfExists(file); Files.deleteIfExists(directory); }
        helper.succeed();
    }

    @GameTest
    public void configurationPublicationRejectsBackgroundWorldAccess(GameTestHelper helper) throws Exception {
        Path directory = Files.createTempDirectory("blindstone-config-thread-test-");
        Path file = directory.resolve("blindstone.json");
        try {
            var manager = new ConfigManager(file);
            var failure = new AtomicReference<Throwable>();
            Thread worker = Thread.startVirtualThread(() -> {
                try { manager.loadInitial(helper.getLevel()); }
                catch (Throwable caught) { failure.set(caught); }
            });
            worker.join(5000);
            helper.assertTrue(!worker.isAlive() && failure.get() instanceof IllegalStateException && !Files.exists(file),
                    "Background publication must fail before touching world bounds or writing defaults");
        } finally { Files.deleteIfExists(file); Files.deleteIfExists(directory); }
        helper.succeed();
    }

    @GameTest
    public void netherLightReuseRequiresOpticallyEquivalentTargets(GameTestHelper helper) {
        var defaults = BlindstoneConfig.defaults();
        var nether = helper.getLevel().getServer().getLevel(net.minecraft.world.level.Level.NETHER);
        helper.assertTrue(defaults.policyFor(nether).preservesNetherLight(), "Default Nether ores are optically identical to netherrack");
        helper.assertTrue(!defaults.policyFor(helper.getLevel()).preservesNetherLight(), "Overworld interiors always require reconstruction");
        for (String target : java.util.List.of("minecraft:glowstone", "minecraft:glass", "minecraft:stone_slab")) {
            var custom = ConfigCodec.decode(ConfigCodec.encode(defaults).replace("minecraft:ancient_debris",target));
            helper.assertTrue(!custom.policyFor(nether).preservesNetherLight(), "Custom target requires reconstruction: "+target);
        }
        helper.succeed();
    }

    @GameTest
    public void diagnosticEvidenceDoesNotPromoteHookLoadingToEnforcementOrTesting(GameTestHelper helper) {
        var diagnostics = diagnostics();
        diagnostics.hookLoaded(BlindstoneDiagnostics.PacketPath.CHUNK_DATA);
        var report = JsonParser.parseString(diagnostics.sanitizedReport(BlindstoneConfig.defaults().forWorldBounds(-64, 320), 1)).getAsJsonObject();
        var evidence = report.getAsJsonObject("coverage").getAsJsonObject("CHUNK_DATA");
        helper.assertTrue(evidence.get("hookLoaded").getAsBoolean() && evidence.get("observed").getAsLong() == 0
                        && evidence.get("filtered").getAsLong() == 0 && !evidence.get("enforcementActive").getAsBoolean()
                        && !evidence.get("automatedTestPassed").getAsBoolean() && !evidence.get("liveTestPassed").getAsBoolean(),
                "Loaded hooks must remain explicitly unobserved, unenforced, and untested");
        helper.assertTrue(report.get("admission").getAsString().equals("DENIED"), "Prototype diagnostics must keep admission denied");
        helper.succeed();
    }

    @GameTest
    public void localDiagnosticReportContainsOnlySanitizedAggregateFields(GameTestHelper helper) throws Exception {
        Path directory = Files.createTempDirectory("blindstone-player-secret-report-test-");
        Path destination = directory.resolve("private-player-identity.json");
        try {
            var diagnostics = diagnostics();
            diagnostics.counts(2, 12, 3);
            diagnostics.failed(BlindstoneDiagnostics.Subsystem.CHUNK_FILTER, BlindstoneDiagnostics.Failure.SERIALIZATION_FAILED);
            diagnostics.increment(BlindstoneDiagnostics.Counter.DROPPED_PACKETS);
            diagnostics.timing(BlindstoneDiagnostics.Timing.PACKET_FILTER, 100);
            for (int i = 0; i < 10; i++) diagnostics.timing(BlindstoneDiagnostics.Timing.TICK_WORK, 999);
            for (int i = 1; i <= 100; i++) diagnostics.timing(BlindstoneDiagnostics.Timing.TICK_WORK, i);
            var config = BlindstoneConfig.defaults().forWorldBounds(-64, 320);
            diagnostics.writeReport(destination, config, 1);
            String contents = Files.readString(destination);
            var report = JsonParser.parseString(contents).getAsJsonObject();
            var ticks = report.getAsJsonObject("timings").getAsJsonObject("TICK_WORK");
            helper.assertTrue(ticks.get("samples").getAsLong() == 110 && ticks.get("recentSamples").getAsInt() == 100
                    && ticks.get("recentP95Nanos").getAsLong() == 95 && ticks.size() == 5,
                    "Keep lifetime totals and only the aggregate nearest-rank p95 for the most recent 100 ticks");
            helper.assertTrue(report.keySet().equals(Set.of("reportSchema", "activation", "admission", "evidenceNotice", "versions", "configuration",
                    "effectiveMinY", "effectiveMaxYExclusive", "configurationGeneration", "activeViewers", "trackedChunks", "backlog",
                    "coverage", "failureCounts", "counters", "timings")), "Reports must expose only the explicit aggregate schema");
            helper.assertTrue(!contents.contains("player-secret") && !contents.contains("private-player-identity") && !contents.contains("UUID")
                            && !contents.contains("BlockPos") && !contents.contains("seed") && !contents.contains("exception"),
                    "Reports must omit file paths, player identifiers, positions, seeds and arbitrary error text");
            helper.assertTrue(report.getAsJsonObject("failureCounts").getAsJsonObject("CHUNK_FILTER").get("SERIALIZATION_FAILED").getAsInt() == 1,
                    "Sanitized failures must retain typed subsystem and count");
            helper.assertTrue(diagnostics.status(config).contains("backlog=3") && diagnostics.status(config).contains("Y[-64,320)"),
                    "Status must show effective bounds and queue state");
        } finally { Files.deleteIfExists(destination); Files.deleteIfExists(directory); }
        helper.succeed();
    }

    @GameTest
    public void disabledEnforcementPreservesHistory(GameTestHelper helper) {
        var d = diagnostics();
        var path = BlindstoneDiagnostics.PacketPath.CHUNK_DATA;
        d.activation(BlindstoneDiagnostics.Activation.ENFORCING);
        d.observed(path, true);
        d.enforcement(path, true);
        d.activation(BlindstoneDiagnostics.Activation.DISABLED_BY_CONSOLE);
        helper.assertTrue(!d.verify().contains("enforced=true") && d.verify().contains("previouslyEnforced=true"),
                "Historical enforcement is distinct from active enforcement");
        var json = JsonParser.parseString(d.sanitizedReport(BlindstoneConfig.defaults().forWorldBounds(-64,320), 1)).getAsJsonObject();
        var evidence = json.getAsJsonObject("coverage").getAsJsonObject(path.name());
        helper.assertTrue(!evidence.get("enforcementActive").getAsBoolean() && evidence.get("observed").getAsInt() == 1,
                "Disable preserves aggregate evidence");
        helper.succeed();
    }

    private static BlindstoneDiagnostics diagnostics() {
        return new BlindstoneDiagnostics(new BlindstoneDiagnostics.Versions("0.1.0", "26.3", "0.19.5", "0.163.0+26.3"));
    }

    private static void fails(GameTestHelper helper, ThrowingRunnable action, Class<? extends Throwable> type) {
        Throwable failure = null;
        try { action.run(); } catch (Throwable caught) { failure = caught; }
        helper.assertTrue(type.isInstance(failure), "Operation must fail with " + type.getSimpleName());
    }
    @FunctionalInterface private interface ThrowingRunnable { void run() throws Exception; }
}
