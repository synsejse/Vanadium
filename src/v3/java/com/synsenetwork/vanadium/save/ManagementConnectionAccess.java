package com.synsenetwork.vanadium.save;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jspecify.annotations.Nullable;

/** What {@link ManagementSaves} needs of a connection to the management server. Its event loop. */
public interface ManagementConnectionAccess {
    /** Takes a message as if it had just arrived. */
    void vanadium$receive(JsonElement message);

    /** Minecraft's own: returns the response, or null if the client wants none. */
    @Nullable JsonObject vanadium$handle(JsonObject request);

    /** What Netty does with an exception while it reads. Minecraft closes the connection. */
    void vanadium$fail(RuntimeException failure) throws Exception;
}
