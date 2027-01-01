package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.serialization.Dynamic;
import com.synsenetwork.vanadium.save.LevelDataAccess;
import com.synsenetwork.vanadium.save.LevelFile;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * Owns the world's {@link LevelFile} while a server runs it. Whoever writes or reads {@code level.dat} through
 * Minecraft's own methods comes after what was saved before, and finds it on the disk as in vanilla. Before a server
 * has the world, while it is converted or restored, all of this is vanilla's. Once the {@link LevelFile} is closed,
 * vanilla's methods write by themselves again, but still one after the other, and only while the world is locked:
 * afterwards it may be another server's.
 */
@Mixin(LevelStorageSource.LevelStorageAccess.class)
public abstract class LevelDataMixin implements LevelDataAccess {
    @Shadow
    @Final
    private LevelStorageSource.LevelDirectory levelDirectory;

    /** Null before a server has the world. */
    @Unique
    private volatile @Nullable LevelFile vanadium$levelFile;

    @Shadow
    public abstract boolean checkForLowDiskSpace();

    /** Throws if the world is unlocked. */
    @Shadow
    protected abstract void checkLock();

    @Override
    public void vanadium$openLevelFile() {
        this.vanadium$levelFile = new LevelFile(this.levelDirectory, () -> this.checkForLowDiskSpace(), Util.ioPool());
    }

    @Override
    public @Nullable LevelFile vanadium$levelFile() {
        LevelFile file = this.vanadium$levelFile;
        return file == null || file.isClosed() ? null : file;
    }

    @Override
    public void vanadium$closeLevelFile() {
        LevelFile file = this.vanadium$levelFile;
        if (file != null) {
            file.close();
        }
    }

    /** The server's own saves only get here once the file is closed. */
    @WrapMethod(method = "saveLevelData(Lnet/minecraft/nbt/CompoundTag;)V")
    private void vanadium$writeInOrder(CompoundTag root, Operation<Void> original) {
        LevelFile file = this.vanadium$levelFile;
        if (file == null) {
            original.call(root);
            return;
        }
        file.saveDirectly(root, () -> {
            // The world may have been unlocked while this thread waited for its turn.
            this.checkLock();
            return original.call(root);
        });
    }

    @WrapMethod(method = "getUnfixedDataTag")
    private Dynamic<?> vanadium$readInOrder(boolean useFallback, Operation<Dynamic<?>> original) {
        LevelFile file = this.vanadium$levelFile;
        if (file == null) {
            return original.call(useFallback);
        }
        return file.runInOrder(() -> original.call(useFallback));
    }

    /** While newer content is unsaved, the older file stays where it is. */
    @WrapMethod(method = "restoreLevelDataFromOld")
    private boolean vanadium$restoreInOrder(Operation<Boolean> original) {
        LevelFile file = this.vanadium$levelFile;
        if (file == null) {
            return original.call();
        }
        return file.runIfWritten(() -> {
            this.checkLock();
            return original.call();
        });
    }

    /** A save between the read and the write would be lost, and so would one that isn't in the file that is read. */
    @WrapMethod(method = "modifyLevelDataWithoutDatafix")
    private void vanadium$changeInOrder(Consumer<CompoundTag> updater, Operation<Void> original) throws IOException {
        LevelFile file = this.vanadium$levelFile;
        if (file == null) {
            original.call(updater);
            return;
        }

        boolean written = file.runIfWritten(() -> {
            original.call(updater);
            return true;
        });
        if (!written) {
            throw new IOException("The newest content of " + this.levelDirectory.dataFile()
                    + " could not be written, so it can't be changed. The log has the reason");
        }
    }

    /** The world is unlocked after the last write, and not during one of Minecraft's own. */
    @WrapMethod(method = "close")
    private void vanadium$unlockInOrder(Operation<Void> original) {
        LevelFile file = this.vanadium$levelFile;
        if (file == null) {
            original.call();
            return;
        }
        file.close();
        file.runInOrder(() -> original.call());
    }
}
