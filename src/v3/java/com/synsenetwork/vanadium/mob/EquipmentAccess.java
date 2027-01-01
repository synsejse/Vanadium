package com.synsenetwork.vanadium.mob;

/** Asks for all of an entity's equipment at once, where vanilla goes through the slots. Server thread. */
public interface EquipmentAccess {
    /** Whether no slot holds anything at this moment. A stack that has been used up counts as nothing. */
    boolean vanadium$isUnequipped();
}
