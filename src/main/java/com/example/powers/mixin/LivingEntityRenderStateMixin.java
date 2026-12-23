package com.example.powers.mixin;

import com.example.powers.client.WallRunState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(LivingEntityRenderState.class)
public class LivingEntityRenderStateMixin implements WallRunState {
    @Unique
    private boolean randomPowers$wallRunning;

    @Override
    public boolean randomPowers$isWallRunning() {
        return randomPowers$wallRunning;
    }

    @Override
    public void randomPowers$setWallRunning(boolean running) {
        randomPowers$wallRunning = running;
    }
}
