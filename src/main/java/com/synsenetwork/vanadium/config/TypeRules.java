package com.synsenetwork.vanadium.config;

import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Exact registry-ID rules, compiled from the configured list only when the list changes. */
final class TypeRules {
    private List<String> source = List.of();
    private Set<Identifier> ids = Set.of();

    /** Validates {@code namespace:type} IDs; throws {@link IllegalArgumentException} for malformed entries. */
    static Set<Identifier> parse(@Nullable List<@Nullable String> rules) {
        if (rules == null) {
            throw new IllegalArgumentException("Type rules must be a list");
        }

        Set<Identifier> ids = new HashSet<>();
        for (String name : rules) {
            if (name == null) {
                throw new IllegalArgumentException("Type IDs must not be null");
            }

            Identifier id = Identifier.tryParse(name);
            if (id == null || name.indexOf(':') <= 0 || name.endsWith(":")) {
                throw new IllegalArgumentException("Expected namespace:type ID, got: " + name);
            }

            ids.add(id);
        }
        return ids;
    }

    void update(List<String> rules) {
        if (!this.source.equals(rules)) {
            this.ids = parse(rules);
            this.source = List.copyOf(rules);
        }
    }

    boolean contains(Identifier id) {
        return this.ids.contains(id);
    }

    /** Lets per-ticker callers skip resolving registry IDs when no rule is configured. */
    boolean isEmpty() {
        return this.ids.isEmpty();
    }

    /** Replaced whenever the rules change: compare by identity to know when cached classifications are stale. */
    Object key() {
        return this.ids;
    }
}
