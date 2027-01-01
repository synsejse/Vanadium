package com.synsenetwork.vanadium.concurrent;

/** What an entity's tick changes that isn't its own ({@link EntityOwnership}), by kind: they are counted. */
public enum ForeignWrite { PUSH, VELOCITY, POSITION, REMOVE, DATA, HURT, MEMORY, PAIR, BLOCK, EXPLOSION, EVENT, OTHER }
