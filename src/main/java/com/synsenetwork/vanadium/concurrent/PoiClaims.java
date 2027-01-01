package com.synsenetwork.vanadium.concurrent;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;

/**
 * The commit step of vanilla's {@code take} and Lithium's {@code takeAt} (docs/src/content/docs/architecture.mdx, "POI
 * locking"). Both find a candidate record first, outside any lock (Lithium's searches even collect them into a list),
 * so by the time they claim, the record may have been removed by a block change, dropped by a section refresh, or
 * detached by a column unload; vanilla then took a ticket on a record nothing would save or find again.
 *
 * <p>Under the section's monitor a claim checks that the storage map (read without loading) still holds that section
 * and that the section still holds that record at its position, then takes a ticket by compare-and-set and runs the
 * dirty callback, which reaches the distance graph: section, then the terminal graph monitor, as a release takes them.
 * Removal, refresh and saving ({@code pack}) are synchronized section methods, so each is ordered entirely before or
 * after a claim. Nothing else runs under the monitor: no caller predicate, no load.
 */
public final class PoiClaims {
    private PoiClaims() {
    }

    /** Takes a ticket of {@code record} if it is still installed in {@code manager} and has one free. */
    public static boolean claim(PoiManager manager, PoiRecord record) {
        BlockPos pos = record.getPos();
        long sectionPos = SectionPos.asLong(pos);
        SectionStorageAccess storage = (SectionStorageAccess) manager;
        Object section = storage.vanadium$installed(sectionPos);
        if (section == null) {
            return false;
        }

        synchronized (section) {
            if (storage.vanadium$installed(sectionPos) != section
                    || ((PoiSectionAccess) section).vanadium$recordAt(pos) != record) {
                return false;
            }

            PoiTicketAccess ticket = (PoiTicketAccess) record;
            if (!ticket.vanadium$takeTicket()) {
                return false;
            }

            ticket.vanadium$markDirty();
            return true;
        }
    }
}
