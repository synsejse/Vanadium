package com.synsenetwork.vanadium.hubbench;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.util.List;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What {@link HubBench} is compared with: the same hub, players and times on v2 with Lithium and C2ME
 * ({@code runHubBenchV2}), or on Fabric API alone ({@code runHubBenchFabric}). Its jars have no class that needs v3.
 * Nothing can hold a mob's tick here, so only {@code hub.stallMillis=0} has a counterpart.
 *
 * <p>Fails before the server starts if other mods than the run's own are loaded.
 */
public final class HubBaseline implements DedicatedServerModInitializer {
    private static final String VANADIUM = "vanadium";
    private static final String V2_VERSIONS = "2.";

    /** What Fabric Loader always has, and this fixture. */
    private static final Set<String> ALWAYS_LOADED =
            Set.of("minecraft", "java", "fabricloader", "mixinextras", "vanadium_hub_baseline");

    /** Fabric API and the modules in it. */
    private static final String FABRIC_API = "fabric-";

    /** In the jar of either version of Vanadium. */
    private static final String VANADIUM_CLASS = "com/synsenetwork/vanadium/VanadiumMod.class";

    @Override
    public void onInitializeServer() {
        String platform = platform(System.getProperty("vanadium.live.mode"));
        HubBenchRun.launch((_, hub, settings) -> new TickObserver(platform, hub, settings));
    }

    /** What the run's server has to be, once that is checked. */
    private static String platform(String mode) {
        return switch (mode) {
            case "hubBenchV2" -> {
                checkV2();
                yield "Vanadium v2 with Lithium and C2ME";
            }
            case "hubBenchFabric" -> {
                checkFabricOnly();
                yield "Fabric API without Vanadium";
            }
            default -> throw new IllegalStateException("this is no run of a baseline: " + mode);
        };
    }

    private static void checkV2() {
        FabricLoader loader = FabricLoader.getInstance();
        for (String mod : List.of(VANADIUM, "lithium", "c2me")) {
            check(loader.isModLoaded(mod), mod + " is not loaded");
        }
        String version = loader.getModContainer(VANADIUM).orElseThrow().getMetadata().getVersion().getFriendlyString();
        check(version.startsWith(V2_VERSIONS), "this is no Vanadium v2: " + version);
    }

    private static void checkFabricOnly() {
        for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
            String id = mod.getMetadata().getId();
            check(ALWAYS_LOADED.contains(id) || id.startsWith(FABRIC_API), id + " is loaded beside Fabric API");
        }
        check(HubBaseline.class.getClassLoader().getResource(VANADIUM_CLASS) == null,
                "Vanadium's classes are on the class path");
    }
}
