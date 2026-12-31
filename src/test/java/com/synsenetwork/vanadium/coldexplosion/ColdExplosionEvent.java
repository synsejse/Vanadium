package com.synsenetwork.vanadium.coldexplosion;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import org.jspecify.annotations.Nullable;

/**
 * A {@code ServerLevel.explode} call (or the load-only control's class load) on the JFR timeline, on its own thread.
 */
@Name("vanadium.ColdExplosion")
@Label("Cold Explosion Fixture Explosion")
@Category({"Vanadium", "Cold Explosion"})
@Description("ServerLevel.explode, from its start to its return, or the load-only ServerExplosion control")
final class ColdExplosionEvent extends Event {
    @Label("Tick")
    int tick;

    @Label("Source")
    @Nullable String source;

    @Label("Route")
    @Nullable String route;
}
