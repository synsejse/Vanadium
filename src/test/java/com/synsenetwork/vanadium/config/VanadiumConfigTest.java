package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.tick.IdleWorkers;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VanadiumConfigTest {
    @Test
    void autoWorkersUseOnePerPhysicalCore() {
        assertEquals(36, WorkerCount.resolve(0, 72, 36), "two sockets x 18 cores x 2 threads");
        assertEquals(16, WorkerCount.resolve(-1, 32, 16), "16 cores with SMT");
        assertEquals(24, WorkerCount.resolve(0, 32, 24), "hybrid: 8 SMT cores + 16 single-thread cores");
    }

    @Test
    void withoutSmtTheServerThreadTakesACore() {
        assertEquals(35, WorkerCount.resolve(0, 36, 36));
        assertEquals(7, WorkerCount.resolve(0, 8, 8));
        assertEquals(3, WorkerCount.resolve(0, 4, 4));
        assertEquals(1, WorkerCount.resolve(0, 2, 2));
        assertEquals(1, WorkerCount.resolve(0, 1, 1), "never below one");
    }

    @Test
    void autoWorkersOnSmallSmtMachines() {
        assertEquals(4, WorkerCount.resolve(0, 8, 4), "4 cores x 2 threads");
        assertEquals(2, WorkerCount.resolve(0, 4, 2), "2 cores x 2 threads");
        assertEquals(1, WorkerCount.resolve(0, 2, 1), "1 core x 2 threads");
        assertEquals(3, WorkerCount.resolve(0, 12, 3), "4 threads per core");
    }

    @Test
    void autoWorkersRespectAProcessorQuota() {
        // A cgroup quota (or -XX:ActiveProcessorCount) lowers availableProcessors
        // but not the cores the process may use.
        assertEquals(3, WorkerCount.resolve(0, 4, 36), "quota of 4 CPUs on the 72-thread machine");
        assertEquals(36, WorkerCount.resolve(0, 48, 36), "a quota above the core count changes nothing");
        assertEquals(36, WorkerCount.resolve(0, 37, 36));
        assertEquals(35, WorkerCount.resolve(0, 36, 36), "a quota of exactly the cores leaves one for the server");
    }

    @Test
    void autoWorkersFallBackToTwoThirdsWithoutTopology() {
        assertEquals(48, WorkerCount.resolve(0, 72, null));
        assertEquals(5, WorkerCount.resolve(0, 8, null), "rounded down");
        assertEquals(2, WorkerCount.resolve(0, 4, null));
        assertEquals(1, WorkerCount.resolve(0, 2, null), "but never below one");
        assertEquals(1, WorkerCount.resolve(0, 1, null));
    }

    @Test
    void explicitWorkerCountsIgnoreTopology() {
        for (Integer cores : Arrays.asList(36, null)) {
            assertEquals(16, WorkerCount.resolve(16, 72, cores));
            assertEquals(48, WorkerCount.resolve(48, 72, cores), "explicit values may exceed the cores");
            assertEquals(2, WorkerCount.resolve(1, 72, cores), "explicit values are floored at two");
            assertEquals(72, WorkerCount.resolve(200, 72, cores), "and capped at available processors");
            assertEquals(2, WorkerCount.resolve(16, 1, cores), "the floor wins over a single processor");
        }
    }

    @Test
    void isolationMustBePositive() {
        VanadiumConfig config = new VanadiumConfig();
        assertEquals(2, config.isolation);
        config.isolation = 0;
        assertThrows(IllegalArgumentException.class, config::validate);
    }

    @Test
    void idleWorkersParsesKnownModesAndRejectsOthers() {
        VanadiumConfig config = new VanadiumConfig();
        assertEquals(IdleWorkers.LEAN, config.idleWorkersMode());
        config.idleWorkers = " Hot ";
        config.validate();
        assertEquals(IdleWorkers.HOT, config.idleWorkersMode());
        config.idleWorkers = "balanced";
        assertEquals(IdleWorkers.BALANCED, config.idleWorkersMode());
        config.idleWorkers = "warm";
        assertThrows(IllegalArgumentException.class, config::validate);
        assertThrows(IllegalArgumentException.class, config::idleWorkersMode);
    }

    @Test
    void typesAreInEffectOnceValidated() {
        Identifier pig = Identifier.parse("minecraft:pig");
        VanadiumConfig config = new VanadiumConfig();
        config.serialEntityTypes.addAll(List.of("minecraft:pig", "example:machine", "minecraft:pig"));
        assertEquals(Set.of(), config.serialEntities());
        config.validate();
        assertEquals(Set.of(pig, Identifier.parse("example:machine")), config.serialEntities());
        assertEquals(Set.of(), config.serialBlockEntities());

        config.serialEntityTypes.clear();
        config.serialBlockEntityTypes.add("minecraft:pig");
        config.validate();
        assertEquals(Set.of(), config.serialEntities());
        assertEquals(Set.of(pig), config.serialBlockEntities());
    }

    @Test
    void malformedTypesAreRejected() {
        for (String invalid : List.of("pig", "minecraft:*", "Minecraft:pig", "minecraft:pig,", ":pig", "minecraft:")) {
            VanadiumConfig config = new VanadiumConfig();
            config.serialBlockEntityTypes.add(invalid);
            IllegalArgumentException failure =
                    assertThrows(IllegalArgumentException.class, config::validate, invalid);
            assertTrue(failure.getMessage().contains("serialBlockEntityTypes"), failure.getMessage());
        }
    }
}
