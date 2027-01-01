package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.structures.EndCityPieces;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * Strongholds, fortresses and End cities as vanilla's class files have them, next to those that the mixins have
 * changed. These have static fields of their own, too. All other classes are the game's.
 */
final class VanillaStructures extends ClassLoader {
    VanillaStructures() {
        super(StructurePiece.class.getClassLoader());
    }

    /** One that puts its pieces together as vanilla does. Only one thread may use those of a loader at a time. */
    Structure create(PieceAssembly.Kind kind) {
        try {
            Class<? extends Structure> type = Class.forName(kind.structureClass(), true, this)
                    .asSubclass(Structure.class);
            return Reflection.create(Reflection.constructor(type, Structure.StructureSettings.class),
                    new Structure.StructureSettings(HolderSet.empty()));
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!isCopied(name)) {
            return super.loadClass(name, resolve);
        }

        synchronized (this.getClassLoadingLock(name)) {
            Class<?> known = this.findLoadedClass(name);
            return known != null ? known : this.define(name);
        }
    }

    private static boolean isCopied(String name) {
        String city = EndCityPieces.class.getName();
        if (name.equals(city) || name.startsWith(city + "$")) {
            return true;
        }

        for (PieceAssembly.Kind kind : PieceAssembly.Kind.values()) {
            if (name.equals(kind.structureClass()) || name.equals(kind.piecesClass())
                    || name.startsWith(kind.piecesClass() + "$")) {
                return true;
            }
        }
        return false;
    }

    private Class<?> define(String name) throws ClassNotFoundException {
        try (InputStream file = this.getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (file == null) {
                throw new ClassNotFoundException(name);
            }
            byte[] bytes = file.readAllBytes();
            return this.defineClass(name, bytes, 0, bytes.length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
