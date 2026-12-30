package quickbuild.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import quickbuild.QuickBuild;

/** Notes how much xp a block really gave, for undo. Counting the orbs isn't enough, as they join onto ones already there. */
@Mixin(Block.class)
public class BlockXp {
    @Inject(method = "popExperience", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ExperienceOrb;award(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/phys/Vec3;I)V"))
    private void quickbuild$note(ServerLevel level, BlockPos pos, int amount, CallbackInfo ci) { QuickBuild.gaveXp(amount); }
}
