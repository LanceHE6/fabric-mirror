package cn.hycer.mirror.network;

import cn.hycer.mirror.config.MirrorConfig;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.util.Map;

/**
 * 玩家转移管理器。
 * 使用 MC 1.20.5+ 官方 Transfer 包，把玩家连接重定向到镜像服或主服。
 */
public class PlayerTransferManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("mirror");

    private static volatile Constructor<ClientboundTransferPacket> transferCtor;
    private static volatile boolean transferCtorHasProperties;

    /**
     * 跨版本构造 ClientboundTransferPacket：
     * - 26.2 / 26.3: (String host, int port)
     * - 26.4+:       (String host, int port, Map<String, String> properties)
     */
    private static ClientboundTransferPacket createTransferPacket(String host, int port) {
        try {
            Constructor<ClientboundTransferPacket> ctor = transferCtor;
            if (ctor == null) {
                synchronized (PlayerTransferManager.class) {
                    ctor = transferCtor;
                    if (ctor == null) {
                        try {
                            ctor = ClientboundTransferPacket.class.getConstructor(String.class, int.class, Map.class);
                            transferCtorHasProperties = true;
                        } catch (NoSuchMethodException e) {
                            ctor = ClientboundTransferPacket.class.getConstructor(String.class, int.class);
                            transferCtorHasProperties = false;
                        }
                        transferCtor = ctor;
                    }
                }
            }
            return transferCtorHasProperties
                    ? ctor.newInstance(host, port, Map.of())
                    : ctor.newInstance(host, port);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to construct ClientboundTransferPacket", e);
        }
    }

    /**
     * 将玩家从主服转移到镜像服。
     * 发送 Transfer 包，客户端直连镜像服公网地址（mirror_public_address:mirror_public_port）。
     */
    public static boolean transferToMirror(ServerPlayer player) {
        MirrorConfig config = MirrorConfig.getInstance();
        String host = config.getPublicAddress();
        int port = config.getMirrorPublicPort();

        player.connection.send(createTransferPacket(host, port));
        LOGGER.info("[Transfer] {} → mirror ({}:{})", player.getName().getString(), host, port);
        return true;
    }

    /**
     * 将玩家从镜像服转移回主服。
     * 发送 Transfer 包，客户端自动重连到主服公网地址。
     */
    public static boolean transferToMain(ServerPlayer player) {
        MirrorConfig config = MirrorConfig.getInstance();
        String host = config.getMainPublicAddress();
        int port = config.getMainPublicPort();

        player.connection.send(createTransferPacket(host, port));
        LOGGER.info("[Transfer] {} → main ({}:{})", player.getName().getString(), host, port);
        return true;
    }
}
