package com.tailscale.tailmod.mixin;

import com.tailscale.tailmod.screen.TailnetScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(Minecraft.class)
public class MinecraftDisconnectMixin {

    @ModifyArg(
            method = "disconnectFromWorld",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/Gui;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"
            ),
            index = 0
    )
    private Screen tailmod$tailnetOnDisconnect(Screen screen) {
        if (screen instanceof JoinMultiplayerScreen) {
            return new TailnetScreen(new TitleScreen());
        }
        return screen;
    }
}
