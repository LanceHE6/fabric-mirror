package cn.hycer.mirror.mixin;

import cn.hycer.mirror.config.MirrorConfig;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;

@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class MirrorOfflineProfileMixin {

    @Unique
    private static final Logger MIRROR_LOGIN_LOGGER = LoggerFactory.getLogger("mirror");

    @Unique
    private static volatile Method mirror$verifyMethod;

    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    private String requestedUsername;

    @Unique
    private static Method mirror$resolveVerifyMethod() throws NoSuchMethodException {
        Method m = mirror$verifyMethod;
        if (m != null) return m;
        synchronized (MirrorOfflineProfileMixin.class) {
            m = mirror$verifyMethod;
            if (m != null) return m;
            // 26.4+ 改名为 startOfflineClientVerification；26.2/26.3 为 startClientVerification
            for (String name : new String[]{"startOfflineClientVerification", "startClientVerification"}) {
                try {
                    m = ServerLoginPacketListenerImpl.class.getDeclaredMethod(name, GameProfile.class);
                    m.setAccessible(true);
                    mirror$verifyMethod = m;
                    return m;
                } catch (NoSuchMethodException ignored) {
                }
            }
            throw new NoSuchMethodException("Neither startOfflineClientVerification nor startClientVerification found");
        }
    }

    @Inject(method = "handleHello", at = @At("HEAD"), cancellable = true, remap = false)
    private void onHandleHello(ServerboundHelloPacket packet, CallbackInfo ci) {
        if (!MirrorConfig.isMirrorInstance()) return;
        if (this.server.usesAuthentication()) return;
        if (!StringUtil.isValidPlayerName(packet.name())) return;
        this.requestedUsername = packet.name();
        try {
            mirror$resolveVerifyMethod().invoke(this, new GameProfile(packet.profileId(), packet.name()));
            ci.cancel();
        } catch (Exception e) {
            MIRROR_LOGIN_LOGGER.error("[Mirror] Failed to invoke offline client verification", e);
        }
    }
}
