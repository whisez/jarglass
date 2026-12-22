package sample.fabric.mixin;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import sample.fabric.RubyMod;
import sample.fabric.item.ModItems;

@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin extends Entity {
    @Shadow protected int lastHurtByPlayerTime;
    @Unique private int rubymod$shield;

    @Shadow public abstract float getHealth();

    @Inject(method = "hurt", at = @At("HEAD"), cancellable = true)
    private void rubymod$onHurt(DamageSource source, float amount, CallbackInfoReturnable<Boolean> cir) {
        if (rubymod$shield > 0 && source.getEntity() instanceof Player p && !p.isCreative()) {
            rubymod$shield -= Math.round(amount);
            lastHurtByPlayerTime = 100;
            cir.setReturnValue(false);
        }
    }

    @ModifyVariable(method = "hurt", at = @At("HEAD"), argsOnly = true)
    private float rubymod$scale(float amount) {
        return getHealth() < 4 ? amount * 0.5F : amount * (float) RubyMod.get().config().power;
    }

    @Inject(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;tick()V"))
    private void rubymod$tick(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (tickCount % 20 == 0 && self.getMainHandItem().is(ModItems.RUBY)) rubymod$shield = Math.min(rubymod$shield + 1, 20);
    }
}
