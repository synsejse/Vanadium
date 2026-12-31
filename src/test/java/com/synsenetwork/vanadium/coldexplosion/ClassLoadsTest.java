package com.synsenetwork.vanadium.coldexplosion;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

final class ClassLoadsTest {
    @Test
    void classLoadLinesAreParsedOnTheUptimeClock() {
        ClassLoads loads = ClassLoads.parse(List.of(
                "[1000ns] java.lang.Object source: shared objects file",
                "not a class load line",
                "[2500ns] net.minecraft.world.level.ServerExplosion source: jar:file:/minecraft.jar",
                "[3000ns] net.caffeinemc.mods.lithium.common.explosion.DirectMappedExplosionBlockCache "
                        + "source: lithium"));
        assertEquals(3, loads.size());
        assertEquals(2500L, loads.firstLoad("net.minecraft.world.level.ServerExplosion"));
        assertNull(loads.firstLoad("net.minecraft.world.level.Missing"));
        // After the start, up to and including the end.
        assertEquals(List.of(1, 2), loads.between(1000, 3000));
        assertEquals(List.of(), loads.between(3000, 4000));
    }
}
