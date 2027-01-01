package com.synsenetwork.vanadium.light;

/**
 * What a level's {@link LightTurns} have done since they began. A block that changes again before anyone has begun with
 * it is taken twice and settled once.
 *
 * @param taken     changes of blocks that were kept from Minecraft's engine
 * @param solved    sections whose block light a worker has computed
 * @param installed blocks whose light Minecraft's engine has from the workers
 * @param givenBack blocks whose light Minecraft's engine computed after all
 */
public record LightProgress(long taken, long solved, long installed, long givenBack) {
}
