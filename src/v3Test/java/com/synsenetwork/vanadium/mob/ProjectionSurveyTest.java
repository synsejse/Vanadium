package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a turn has evidence for the server thread, and what ends it. */
final class ProjectionSurveyTest {
    /** Full, and notices steps, as redstone ore does. */
    private static final TerrainBlock ORE = new TerrainBlock(3, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    /** Without a shape, and notices touches. */
    private static final TerrainBlock PLATE = new TerrainBlock(4, CollisionShape.EMPTY, ShapeDependence.NONE);

    /** Those of {@link FlatTerrain}, and the ones above. */
    private static final BlockResponses RESPONSES = new BlockResponses(
            new float[] {0.0F, 1.0F, BlockResponses.UNKNOWN_TOP, 1.0F, 0.0F},
            new boolean[] {true, true, false, true, false}, new boolean[] {true, true, true, false, true});

    private static final Vec3 PLACE = new Vec3(0.5, 0.0, 0.5);

    private final FlatTerrain terrain = new FlatTerrain();
    private final ProjectionSurvey survey = new ProjectionSurvey(RESPONSES);

    private static MobBody standing(Vec3 position) {
        return FlatTerrain.body(position, Vec3.ZERO, true);
    }

    private @Nullable ProjectionEvidence walk(Vec3 from, Vec3 to) {
        return this.survey.survey(standing(from), standing(to), this.terrain);
    }

    private ProjectionEvidence evidence(Vec3 from, Vec3 to) {
        return Objects.requireNonNull(this.walk(from, to), "no evidence on open ground");
    }

    @Test
    void openGroundIsProven() {
        ProjectionEvidence evidence = this.evidence(PLACE, PLACE);
        assertEquals(Optional.of(new BlockPos(0, -1, 0)), evidence.support());
        assertTrue(evidence.isCurrent(this.terrain));
        assertTrue(evidence.coversWayFrom(PLACE));
    }

    @Test
    void itIsAboutOneSizeAtOnePlace() {
        MobTraits traits = FlatTerrain.TRAITS;
        ProjectionEvidence evidence = this.evidence(PLACE, PLACE);
        assertTrue(evidence.isAbout(new Vec3(0.5, 0.0, 0.5), traits.width(), traits.height(), traits.eyeHeight()));
        assertFalse(evidence.isAbout(PLACE.add(1.0E-9, 0.0, 0.0), traits.width(), traits.height(),
                traits.eyeHeight()));
        assertFalse(evidence.isAbout(PLACE, 1.0F, traits.height(), traits.eyeHeight()));
        assertFalse(evidence.isAbout(PLACE, traits.width(), 1.0F, traits.eyeHeight()));
        assertFalse(evidence.isAbout(PLACE, traits.width(), traits.height(), 0.5F));
    }

    @Test
    void whoStaysKeepsTheSameEvidence() {
        ProjectionEvidence evidence = this.evidence(PLACE, PLACE);
        MobBody body = standing(PLACE).withEvidence(evidence);
        assertSame(evidence, this.survey.survey(body, standing(PLACE), this.terrain));
        assertNotSame(evidence, this.survey.survey(body, standing(PLACE.add(0.01, 0.0, 0.0)), this.terrain));

        // In the same section, but not near.
        this.terrain.put(9, 9, 9, FlatTerrain.STONE);
        ProjectionEvidence later = this.survey.survey(body, standing(PLACE), this.terrain);
        assertNotNull(later);
        assertNotSame(evidence, later);
        assertTrue(later.isCurrent(this.terrain));
    }

    /** Also if the edit is taken back: the evidence can't tell what happened in between. */
    @Test
    void anEditAfterThePublicationEndsIt() {
        ProjectionEvidence evidence = this.evidence(PLACE, PLACE);
        this.terrain.put(0, 0, 0, PLATE);
        assertFalse(evidence.isCurrent(this.terrain));
        this.terrain.put(0, 0, 0, TerrainBlock.AIR);
        assertFalse(evidence.isCurrent(this.terrain));
        assertTrue(this.evidence(PLACE, PLACE).isCurrent(this.terrain));
    }

    /** At a section's corner at negative coordinates, where the support is in another section than the feet. */
    @Test
    void everySectionThatWasReadCounts() {
        Vec3 corner = new Vec3(-15.9, 0.0, -15.9);
        for (BlockPos edited : List.of(new BlockPos(-16, -1, -16), new BlockPos(-16, 9, -16),
                new BlockPos(-17, 9, -16), new BlockPos(-16, 9, -17), new BlockPos(-17, 9, -17))) {
            ProjectionEvidence evidence = this.evidence(corner, corner);
            this.terrain.put(40, 0, 40, this.terrain.section(2, 0, 2).block(40, 0, 40).equals(TerrainBlock.AIR)
                    ? FlatTerrain.STONE : TerrainBlock.AIR);
            assertTrue(evidence.isCurrent(this.terrain), "after an edit far away");
            this.terrain.put(edited.getX(), edited.getY(), edited.getZ(), ORE);
            assertFalse(evidence.isCurrent(this.terrain), () -> "after an edit at " + edited);
            this.terrain.put(edited.getX(), edited.getY(), edited.getZ(),
                    edited.getY() < 0 ? FlatTerrain.STONE : TerrainBlock.AIR);
        }
    }

    /** The server thread may have missed turns, and comes from further away than the last of them. */
    @Test
    void aLongerWayIsCoveredOnlyInTheSameBlocks() {
        ProjectionEvidence evidence = this.evidence(PLACE, PLACE.add(0.01, 0.0, 0.0));
        assertTrue(evidence.coversWayFrom(PLACE));
        assertTrue(evidence.coversWayFrom(PLACE.add(0.0, 0.0, 0.02)));
        assertFalse(evidence.coversWayFrom(PLACE.add(-0.2, 0.0, 0.0)), "from beside another block");
        assertFalse(evidence.coversWayFrom(PLACE.add(0.0, 1.5, 0.0)), "from above");
        assertFalse(evidence.coversWayFrom(PLACE.add(30.0, 0.0, 0.0)), "from far away");

        ProjectionEvidence crossing = this.evidence(PLACE, PLACE.add(-0.2, 0.0, 0.0));
        assertTrue(crossing.coversWayFrom(PLACE));
    }

    @Test
    void whatActsOnTheMobIsLeftToVanilla() {
        // The box ends in the next block along x.
        Vec3 place = new Vec3(0.7, 0.0, 0.5);
        for (TerrainBlock block : List.of(FlatTerrain.WATER, PLATE)) {
            this.terrain.put(1, 0, 0, block);
            assertNull(this.walk(place, place), () -> "at its side in " + block);
            assertNull(this.walk(place, PLACE), () -> "on its way out of " + block);
            assertNotNull(this.walk(PLACE, PLACE), () -> "beside " + block);
            this.terrain.put(1, 0, 0, TerrainBlock.AIR);
        }

        this.terrain.put(0, -1, 0, ORE);
        assertNull(this.walk(PLACE, PLACE), "on a block that notices steps");
        this.terrain.put(0, -1, 0, FlatTerrain.STONE);
        assertNotNull(this.walk(PLACE, PLACE));
    }

    @Test
    void aBlockAtTheEyesIsLeftToVanilla() {
        // A block higher, so that the eyes and the feet are in different blocks.
        MobTraits tall = new MobTraits(0.9F, 1.4F, 1.3F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);
        MobBody body = standing(PLACE).withTraits(tall);
        assertNotNull(this.survey.survey(body, body, this.terrain));
        this.terrain.put(0, 1, 0, FlatTerrain.STONE);
        assertNull(this.survey.survey(body, body, this.terrain));
    }

    @Test
    void withoutSureSupportThereIsNone() {
        MobBody before = standing(PLACE);
        assertNull(this.survey.survey(before, FlatTerrain.body(PLACE, Vec3.ZERO, false), this.terrain), "in the air");
        assertNull(this.survey.survey(before, before.handBack(), this.terrain), "handed back");
        assertNull(this.walk(PLACE, new Vec3(1.0, 0.0, 0.5)), "between two blocks");
        assertNull(this.walk(PLACE.add(9.0, 0.0, 0.0), PLACE), "after a teleport");

        // Its side still holds the mob, but only vanilla finds out which block does.
        this.terrain.put(0, -1, 0, TerrainBlock.AIR);
        assertNull(this.walk(new Vec3(0.9, 0.0, 0.5), new Vec3(0.9, 0.0, 0.5)), "over an edge");
    }

    @Test
    void missingTerrainProvesNothing() {
        TerrainView nothing = (_, _, _) -> null;
        assertNull(this.survey.survey(standing(PLACE), standing(PLACE), nothing));
        // Only the section beside the one with the support.
        TerrainView withoutWest = (x, y, z) -> x < 0 ? null : this.terrain.section(x, y, z);
        Vec3 atBorder = new Vec3(0.3, 0.0, 0.5);
        assertNull(this.survey.survey(standing(atBorder), standing(atBorder), withoutWest));
        assertNotNull(this.survey.survey(standing(PLACE), standing(PLACE), withoutWest));

        ProjectionEvidence evidence = this.evidence(atBorder, atBorder);
        assertFalse(evidence.isCurrent(withoutWest), "after the chunk beside has gone");
    }

    @Test
    void onlyThePoseThatItIsAboutKeepsIt() {
        MobBody body = standing(PLACE).withEvidence(this.evidence(PLACE, PLACE));
        assertNotNull(body.withChores(MobChores.NONE).evidence());
        assertNotNull(body.handBack().evidence());
        assertNull(body.movedTo(body.pose(), Vec3.ZERO).evidence());
    }
}
