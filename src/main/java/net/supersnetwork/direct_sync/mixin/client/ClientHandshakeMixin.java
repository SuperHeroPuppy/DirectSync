package net.supersnetwork.direct_sync.mixin.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.supersnetwork.direct_sync.DirectSyncClient;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientHandshakePacketListenerImpl.class)
public abstract class ClientHandshakeMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private Screen parent;
    @Shadow @Final private ServerData serverData;

    @Inject(method = "onDisconnect", at = @At("TAIL"))
    private void directsync$showUpdate(Component reason, CallbackInfo ci) {
        DirectSyncClient.onLoginDisconnect((ClientHandshakePacketListenerImpl) (Object) this,
                minecraft, parent, serverData, reason);
    }
}
