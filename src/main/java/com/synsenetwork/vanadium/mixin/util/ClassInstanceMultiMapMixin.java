package com.synsenetwork.vanadium.mixin.util;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.caffeinemc.mods.lithium.common.world.chunk.ClassGroupFilterableList;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Entity sections are read by every AI query on every worker while entities move between them.
 * Per-class lists are copy-on-write and are never replaced, so {@link #find} returns one cached
 * read-only view per class: a hit takes no lock and allocates nothing, where vanilla allocated a
 * capturing lambda and a wrapper on every call (about 9% of all allocation with thousands of mobs).
 * Adds, removes and the first lookup of a class serialize, so a list built for a new class cannot
 * miss an entity added concurrently.
 *
 * <p>Also provides Lithium's entity class groups (in place of Lithium's own single-threaded lists, whose
 * mixin {@code compat.Lithium} cancels) with the same copy-on-write rules. Lithium's entity collision,
 * cramming and projectile-collision shortcuts query them; without them those shortcuts stay off.
 */
@Mixin(ClassInstanceMultiMap.class)
public abstract class ClassInstanceMultiMapMixin<T> implements ClassGroupFilterableList<T> {
    @Shadow
    @Final
    @Mutable
    private Map<Class<?>, List<T>> byClass;

    @Shadow
    @Final
    @Mutable
    private List<T> allInstances;

    @Shadow
    @Final
    private Class<T> baseClass;

    @Unique
    private Map<Class<?>, Collection<?>> vanadium$views;

    @Unique
    private Map<EntityClassGroup, List<T>> vanadium$groups;

    @Unique
    private Map<EntityClassGroup, Collection<T>> vanadium$groupViews;

    /** Installed explicitly; see AGENTS.md on shadowed field initializers. The map is still empty here. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentLists(Class<T> baseClass, CallbackInfo ci) {
        this.allInstances = new CopyOnWriteArrayList<>();
        this.byClass = new ConcurrentHashMap<>();
        this.byClass.put(baseClass, this.allInstances);
        this.vanadium$views = new ConcurrentHashMap<>();
        this.vanadium$groups = new ConcurrentHashMap<>();
        this.vanadium$groupViews = new ConcurrentHashMap<>();
    }

    /** Vanilla's add to every matching class list, serialized with class-list creation, then Lithium's groups. */
    @WrapMethod(method = "add")
    private boolean vanadium$add(T instance, Operation<Boolean> original) {
        synchronized (this) {
            boolean success = original.call(instance);
            if (!this.vanadium$groups.isEmpty()) {
                for (Map.Entry<EntityClassGroup, List<T>> entry : this.vanadium$groups.entrySet()) {
                    if (entry.getKey().contains((Entity) instance)) {
                        entry.getValue().add(instance);
                    }
                }
            }
            return success;
        }
    }

    /** As {@link #vanadium$add}, for removal. */
    @WrapMethod(method = "remove")
    private boolean vanadium$remove(Object object, Operation<Boolean> original) {
        synchronized (this) {
            boolean success = original.call(object);
            if (!this.vanadium$groups.isEmpty()) {
                for (List<T> members : this.vanadium$groups.values()) {
                    members.remove(object);
                }
            }
            return success;
        }
    }

    /**
     * @author Vanadium
     * @reason Cached views: lock-free and allocation-free after the first lookup of a class.
     */
    @SuppressWarnings("unchecked")
    @Overwrite
    public <S> Collection<S> find(Class<S> index) {
        Collection<?> view = this.vanadium$views.get(index);
        if (view != null) {
            return (Collection<S>) view;
        }
        if (!this.baseClass.isAssignableFrom(index)) {
            throw new IllegalArgumentException("Don't know how to search for " + index);
        }

        synchronized (this) {
            view = this.vanadium$views.get(index);
            if (view == null) {
                List<T> instances = this.byClass.get(index);
                if (instances == null) {
                    List<T> matching = new ArrayList<>();
                    for (T instance : this.allInstances) {
                        if (index.isInstance(instance)) {
                            matching.add(instance);
                        }
                    }
                    instances = new CopyOnWriteArrayList<>(matching);
                    this.byClass.put(index, instances);
                }
                view = Collections.unmodifiableCollection(instances);
                this.vanadium$views.put(index, view);
            }
            return (Collection<S>) view;
        }
    }

    /** Lithium's class-group lookup; same lock-free hits and serialized creation as {@link #find}. */
    @Override
    public Collection<T> lithium$getAllOfGroupType(EntityClassGroup group) {
        Collection<T> view = this.vanadium$groupViews.get(group);
        if (view != null) {
            return view;
        }

        synchronized (this) {
            view = this.vanadium$groupViews.get(group);
            if (view == null) {
                List<T> matching = new ArrayList<>();
                for (T instance : this.allInstances) {
                    if (group.contains((Entity) instance)) {
                        matching.add(instance);
                    }
                }
                List<T> members = new CopyOnWriteArrayList<>(matching);
                this.vanadium$groups.put(group, members);
                view = Collections.unmodifiableCollection(members);
                this.vanadium$groupViews.put(group, view);
            }
            return view;
        }
    }
}
