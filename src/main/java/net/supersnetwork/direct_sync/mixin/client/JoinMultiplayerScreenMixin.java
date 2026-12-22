package net.supersnetwork.direct_sync.mixin.client;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import net.supersnetwork.direct_sync.DirectSyncSettingsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(JoinMultiplayerScreen.class)
public abstract class JoinMultiplayerScreenMixin extends Screen {
    protected JoinMultiplayerScreenMixin(Component title) { super(title); }

    @Inject(method = "init", at = @At("TAIL"))
    private void directsync$addSettings(CallbackInfo ci) {
        addRenderableWidget(DirectSyncSettingsScreen.chainButton(width - 28, 5, button ->
                minecraft.setScreen(new DirectSyncSettingsScreen(this))));
    }
}
