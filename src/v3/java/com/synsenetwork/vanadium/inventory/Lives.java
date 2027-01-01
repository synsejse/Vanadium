package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import org.jspecify.annotations.Nullable;

/** Whether what an operation was meant for is still what is there. */
final class Lives {
    private Lives() {
    }

    /**
     * What the plan has for the image so far, or null if another life or none is there. The plan depends on the image
     * either way, so a refusal is checked like a change.
     */
    static <T> @Nullable T current(Plan plan, Image<T> image, long life) {
        plan.require(image);
        return image.isPresent() && image.life() == life ? plan.draft(image) : null;
    }
}
