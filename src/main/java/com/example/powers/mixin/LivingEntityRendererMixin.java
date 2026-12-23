package com.example.powers.mixin;

import com.example.powers.client.WallRunClient;
import com.example.powers.client.WallRunState;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntityRenderer.class)
public class LivingEntityRendererMixin {
    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V", at = @At("TAIL"))
    private void randomPowers$extract(LivingEntity entity, LivingEntityRenderState state, float partialTick, CallbackInfo ci) {
        boolean running = entity instanceof Player && WallRunClient.isWallRunning(entity.getId());
        ((WallRunState) state).randomPowers$setWallRunning(running);
        if (!running) return;
        // Face the wall squarely and keep the legs running.
        state.bodyRot = Math.round(entity.getYRot() / 90.0F) * 90.0F;
        state.yRot = 0.0F;
        state.xRot = 0.0F;
        state.walkAnimationSpeed = 1.0F;
        state.walkAnimationPos = state.ageInTicks * 1.3F;
    }

    @Inject(method = "setupRotations", at = @At("TAIL"))
    private void randomPowers$tilt(LivingEntityRenderState state, PoseStack poseStack, float bodyRot, float scale, CallbackInfo ci) {
        if (!((WallRunState) state).randomPowers$isWallRunning()) return;
        // Move the feet onto the wall, then tip the body so the wall is the "floor".
        poseStack.translate(0.0F, 0.9F, -0.3F);
                poseStack.rotate(Axis.XP, (float) (Math.PI / 2.0));
    }
}
