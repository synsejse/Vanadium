package com.synsenetwork.vanadium.playerfile;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Writes {@code usercache.json} as Minecraft's {@code CachedUserNameToIdResolver} does. One thread at a time. */
final class UserCacheFormat {
    /** As many as Minecraft writes. It keeps more in memory. */
    static final int MAX_PROFILES = 1000;

    /** As on Linux. A missing target prevents toRealPath from following the chain for us. */
    private static final int MAX_LINKS = 40;

    private static final Gson GSON = new GsonBuilder().create();

    private UserCacheFormat() {
    }

    /**
     * Replaces the file at once, and throws if the profiles didn't get into it.
     *
     * @param profiles in any order
     */
    static void write(Path file, List<CachedProfile> profiles) throws IOException {
        PlayerFileFormat.replaceJson(target(file), encode(profiles), GSON);
    }

    /** The most recent ones first, which is the order that Minecraft reads them in. */
    private static JsonArray encode(List<CachedProfile> profiles) {
        List<CachedProfile> recent = new ArrayList<>(profiles);
        recent.sort(Comparator.comparingLong(CachedProfile::lastAccess).reversed());

        DateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT);
        JsonArray entries = new JsonArray();
        for (CachedProfile profile : recent.subList(0, Math.min(recent.size(), MAX_PROFILES))) {
            JsonObject entry = new JsonObject();
            profile.player().appendTo(entry);
            entry.addProperty("expiresOn", dateFormat.format(new Date(profile.expiresAtMillis())));
            entries.add(entry);
        }
        return entries;
    }

    /** Minecraft writes through a link, for example to a file that servers share. Replacing the link would end that. */
    private static Path target(Path file) throws IOException {
        Path target = file;
        for (int links = 0; Files.isSymbolicLink(target); links++) {
            if (links == MAX_LINKS) {
                throw new FileSystemLoopException(file.toString());
            }
            target = target.resolveSibling(Files.readSymbolicLink(target));
        }
        return target;
    }
}
