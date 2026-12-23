package com.example.powers.client;

/** Extra flag added to the game's render state (see LivingEntityRenderStateMixin). */
public interface WallRunState {
    boolean randomPowers$isWallRunning();

    void randomPowers$setWallRunning(boolean running);
}
