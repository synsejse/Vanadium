package com.synsenetwork.vanadium.light;

import org.jspecify.annotations.Nullable;

/** A chunk's sections as light sees them, kept with the chunk for as long as that is loaded. Server thread. */
public interface LightSectionsAccess {
    /** By section index. Null where nobody has copied the section since a block in it changed for the light. */
    @Nullable LightSection[] vanadium$lightSections();
}
