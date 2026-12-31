package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.tick.IdleWorkers;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VanadiumConfigTest {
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
