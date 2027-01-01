package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure.templatesystem;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * All structures of the server share the templates, and each template remembers in a plain map where its jigsaws and
 * markers are. Workers look these up at the same time, also while the dispatcher places a structure.
 */
@Mixin(StructureTemplate.Palette.class)
public abstract class TemplatePaletteMixin {
    @Shadow
    @Final
    @Mutable
    private Map<Block, List<StructureTemplate.StructureBlockInfo>> cache;

    @Redirect(method = "<init>", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate$Palette;"
                    + "cache:Ljava/util/Map;",
            opcode = Opcodes.PUTFIELD))
    private void vanadium$shareBlocks(StructureTemplate.Palette palette,
            Map<Block, List<StructureTemplate.StructureBlockInfo>> vanilla) {
        this.cache = new ConcurrentHashMap<>();
    }

    /** Looks through the template without the map's lock. Threads that do so together find the same. */
    @Redirect(method = "blocks(Lnet/minecraft/world/level/block/Block;)Ljava/util/List;",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;"
                    + "Ljava/util/function/Function;)Ljava/lang/Object;"))
    private Object vanadium$findBlocks(Map<Object, Object> cache, Object filter, Function<Object, Object> search) {
        Object known = cache.get(filter);
        if (known != null) {
            return known;
        }

        Object found = search.apply(filter);
        Object first = cache.putIfAbsent(filter, found);
        return first == null ? found : first;
    }
}
