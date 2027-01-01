package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.publication.Kind;

import java.util.UUID;

/**
 * Says at a rider's key which boat's turns move it. It comes and goes in the same plans as the {@link VehicleTree}, so
 * no rider is in two trees, and a turn that requires its tree needs to look at no claim.
 */
record RiderClaim(UUID boat) {
    static final Kind<RiderClaim> KIND = Kind.inMemory(252, "rider claim");
}
