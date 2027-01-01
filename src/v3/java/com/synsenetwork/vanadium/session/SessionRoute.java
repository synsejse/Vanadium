package com.synsenetwork.vanadium.session;

/**
 * Whom an action came from and where its result belongs. A new connection, a new player after a respawn and a new view
 * after travel each have a life of their own. Their numbers only rise, so no life comes back.
 */
public record SessionRoute(long sessionLife, long playerLife, long viewLife) {
}
