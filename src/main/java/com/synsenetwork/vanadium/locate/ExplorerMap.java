package com.synsenetwork.vanadium.locate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.jspecify.annotations.Nullable;

/**
 * A map to a structure that was found in the background. The land around it is drawn there as well, so that the server
 * thread only has to put the map in its place.
 *
 * @param target the structure
 * @param data what the map shows
 */
public record ExplorerMap(BlockPos target, MapItemSavedData data) {
    /** In degrees, as {@link MapItemSavedData#addTargetDecoration} turns the mark. */
    private static final double MARK_ROTATION = 180;

    /** What the calling thread draws on, for {@code MapItemMixin}. */
    private static final ThreadLocal<@Nullable MapItemSavedData> DRAWING = new ThreadLocal<>();

    /** Draws the land around {@code target} as {@code MapItem.renderBiomePreviewMap} does. */
    public static ExplorerMap draw(ServerLevel level, BlockPos target, byte zoom) {
        MapItemSavedData data = MapItemSavedData.createFresh(target.getX(), target.getZ(), zoom, true, true,
                level.dimension());
        DRAWING.set(data);
        try {
            MapItem.renderBiomePreviewMap(level, ItemStack.EMPTY);
        } finally {
            DRAWING.remove();
        }
        return new ExplorerMap(target, data);
    }

    /** What the running {@link #draw} draws on, which no map has yet; null outside of one. */
    public static @Nullable MapItemSavedData drawing() {
        return DRAWING.get();
    }

    /**
     * Makes this the map {@code id}, which {@code stack} got before the search began. Whoever took a copy meanwhile,
     * for example bought it from a cartographer, sees the structure too: the map itself has the mark, not only the
     * stack.
     */
    public void install(ServerLevel level, ItemStack stack, MapId id, Holder<MapDecorationType> mark) {
        level.setMapData(id, this.data);
        this.data.addDecoration(mark, level, "+", this.target.getX(), this.target.getZ(), MARK_ROTATION, null);
        if (id.equals(stack.get(DataComponents.MAP_ID))) {
            MapItemSavedData.addTargetDecoration(stack, this.target, "+", mark);
        }
    }

    /** Nothing was found: as in vanilla, {@code stack} is no map then. */
    public static void discard(ItemStack stack, MapId id) {
        if (id.equals(stack.get(DataComponents.MAP_ID))) {
            stack.remove(DataComponents.MAP_ID);
        }
    }
}
