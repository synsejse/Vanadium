package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Stone below y = 0 as far as one looks, with single blocks changed. Made without Minecraft's registries. */
final class FlatTerrain implements TerrainView {
    static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    static final TerrainBlock WATER = new TerrainBlock(2, CollisionShape.EMPTY, ShapeDependence.NONE);

    /** Of air, stone and water, by the ids above. */
    static final GroundTable GROUND = new GroundTable(new float[] {0.6F, 0.6F, 0.0F});

    /** Of the same blocks. Water has no top, as only vanilla knows who stands on it. */
    static final BlockResponses RESPONSES = new BlockResponses(new float[] {0.0F, 1.0F, BlockResponses.UNKNOWN_TOP},
            new boolean[] {true, true, false}, new boolean[] {true, true, true});

    /** Close to a grown pig's. */
    static final MobTraits TRAITS = new MobTraits(0.9F, 0.9F, 0.765F, 0.25F, 0.08, 0.6F, 0.42F, 1.0F, 1.0F);

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    void put(int x, int y, int z, TerrainBlock block) {
        this.sections.compute(SectionPos.of(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                        SectionPos.blockToSectionCoord(z)),
                (pos, section) -> (section == null ? create(pos) : section).withBlock(x, y, z, block));
    }

    @Override
    public TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        return this.sections.computeIfAbsent(SectionPos.of(sectionX, sectionY, sectionZ), FlatTerrain::create);
    }

    /** Only the two uppermost layers of stone, which is as deep as anything looks. */
    private static TerrainSection create(SectionPos pos) {
        TerrainSection section = TerrainSection.air(pos.x(), pos.y(), pos.z());
        if (pos.y() != -1) {
            return section;
        }
        for (int x = pos.minBlockX(); x <= pos.maxBlockX(); x++) {
            for (int z = pos.minBlockZ(); z <= pos.maxBlockZ(); z++) {
                section = section.withBlock(x, -1, z, STONE).withBlock(x, -2, z, STONE);
            }
        }
        return section;
    }

    static MobBody body(Vec3 position, Vec3 velocity, boolean onGround) {
        MobPose pose = new MobPose(position, velocity, 0.0F, 0.0F, 0.0F, onGround, false, 0.0);
        return MobBody.adopted(TRAITS, pose, 1, 0);
    }

    /** An input under which a body begins no stroll. */
    static HostInput idle(Vec3 impulse) {
        return new HostInput(impulse, true, null, 0.0, 0.0);
    }
}
