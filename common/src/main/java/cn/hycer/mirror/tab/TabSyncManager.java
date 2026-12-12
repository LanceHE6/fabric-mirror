package cn.hycer.mirror.tab;

import cn.hycer.mirror.config.MirrorConfig;
import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Multimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 跨服 Tab 列表管理器。
 * 负责收集本服玩家信息同步至对端，同时将对端玩家以带前缀标签（[镜像服]/[主服]）排在 Tab 下方下发给本服客户端。
 * 对端未开启或无在线玩家时，不显示任何多余条目，本服 Tab 保持原样。
 */
public class TabSyncManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("mirror-tab");
    private static final TabSyncManager INSTANCE = new TabSyncManager();

    private static final int SYNC_TICK_INTERVAL = 100; // 每 5 秒检查一次延迟/状态变化

    private static final EnumSet<ClientboundPlayerInfoUpdatePacket.Action> TAB_ACTIONS = EnumSet.of(
            ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LISTED,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LATENCY,
            ClientboundPlayerInfoUpdatePacket.Action.UPDATE_LIST_ORDER
    );

    private static volatile Field entriesField;

    private volatile MinecraftServer server;
    private volatile TabSyncChannel channel;
    private final List<TabPlayerEntry> remotePlayers = new CopyOnWriteArrayList<>();
    private final Set<UUID> lastSentRemoteUuids = Collections.synchronizedSet(new HashSet<>());
    private volatile List<TabPlayerEntry> lastBroadcastEntries = null;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean eventsRegistered = new AtomicBoolean(false);
    private int tickCounter = 0;

    private TabSyncManager() {}

    public static TabSyncManager getInstance() {
        return INSTANCE;
    }

    public void init(MinecraftServer server) {
        this.server = server;
        MirrorConfig config = MirrorConfig.getInstance();
        boolean isMirror = MirrorConfig.isMirrorInstance();

        int channelPort = config.getTabSyncPort();

        // 主服作为 Server 端，镜像服作为 Client 端；建连/重连后主动强制全量同步一次
        this.channel = new TabSyncChannel(
                !isMirror,
                channelPort,
                this::handleMessage,
                () -> {
                    MinecraftServer srv = this.server;
                    if (srv != null && active.get()) {
                        srv.execute(() -> broadcastLocalPlayers(null, true));
                    }
                }
        );
        this.active.set(true);
        this.channel.start();

        if (eventsRegistered.compareAndSet(false, true)) {
            // 监听玩家进出服，触发同步
            ServerPlayConnectionEvents.JOIN.register((handler, sender, srv) -> {
                if (!active.get()) return;
                ServerPlayer joined = handler.getPlayer();
                UUID joinedUuid = joined.getUUID();
                srv.execute(() -> {
                    // 若该玩家刚从对端 Transfer 过来，先把他从缓存的对端列表里移除，避免短时重复或误删
                    boolean removedFromRemote = remotePlayers.removeIf(rp -> joinedUuid.equals(rp.getUuid()));
                    broadcastLocalPlayers(null, true);
                    if (removedFromRemote) {
                        updateRemoteTab();
                    }
                    // 给新加入的玩家下发当前的对端列表（已自动排除本服在线玩家）
                    sendRemoteListToPlayer(joined);
                });
            });

            ServerPlayConnectionEvents.DISCONNECT.register((handler, srv) -> {
                if (!active.get()) return;
                UUID leavingUuid = handler.getPlayer().getUUID();
                srv.execute(() -> broadcastLocalPlayers(leavingUuid, true));
            });

            // 定时增量刷新（同步延迟/皮肤变化）
            ServerTickEvents.END_SERVER_TICK.register(srv -> {
                if (!active.get()) return;
                tickCounter++;
                if (tickCounter % SYNC_TICK_INTERVAL != 0) return;
                TabSyncChannel ch = this.channel;
                if (ch != null && ch.hasConnection()) {
                    broadcastLocalPlayers(null, false);
                }
            });
        }

        LOGGER.info("[TabSyncManager] Initialized on {} mode, sync port: {}", isMirror ? "MIRROR" : "MAIN", channelPort);
    }

    public void shutdown() {
        if (!active.compareAndSet(true, false)) return;

        TabSyncChannel ch = this.channel;
        if (ch != null) {
            ch.broadcast(new TabSyncMessage("OFFLINE", null));
            ch.stop();
        }
        remotePlayers.clear();
        lastBroadcastEntries = null;
        lastSentRemoteUuids.clear();
    }

    /**
     * 收到对端服的消息
     */
    private void handleMessage(TabSyncMessage msg) {
        MinecraftServer srv = this.server;
        if (srv == null || !active.get()) return;
        srv.execute(() -> {
            if (!active.get()) return;
            if ("OFFLINE".equals(msg.getType())) {
                remotePlayers.clear();
                clearRemoteTab();
                return;
            }

            if ("UPDATE".equals(msg.getType())) {
                List<TabPlayerEntry> list = msg.getPlayers();
                remotePlayers.clear();
                if (list != null) {
                    remotePlayers.addAll(list);
                }
                updateRemoteTab();
            }
        });
    }

    /**
     * 广播本服玩家给对端服
     */
    public void broadcastLocalPlayers() {
        broadcastLocalPlayers(null, true);
    }

    private void broadcastLocalPlayers(UUID excludeUuid, boolean force) {
        MinecraftServer srv = this.server;
        TabSyncChannel ch = this.channel;
        if (srv == null || ch == null || !active.get()) return;

        List<TabPlayerEntry> entries = new ArrayList<>();
        for (ServerPlayer player : srv.getPlayerList().getPlayers()) {
            GameProfile profile = player.getGameProfile();
            if (excludeUuid != null && excludeUuid.equals(profile.id())) {
                continue;
            }
            String skinVal = null;
            String skinSig = null;

            PropertyMap props = profile.properties();
            if (props != null && props.containsKey("textures")) {
                for (Property prop : props.get("textures")) {
                    skinVal = prop.value();
                    skinSig = prop.signature();
                    break;
                }
            }

            int latency = player.connection != null ? player.connection.latency() : 0;
            entries.add(new TabPlayerEntry(profile.id(), profile.name(), skinVal, skinSig, latency));
        }

        if (!force && entries.equals(lastBroadcastEntries)) {
            return;
        }
        lastBroadcastEntries = entries;
        ch.broadcast(new TabSyncMessage("UPDATE", entries));
    }

    /**
     * 收集本服当前在线玩家的 UUID（用于防护，绝不把本服玩家当成对端玩家添加或误删）
     */
    private Set<UUID> getLocalPlayerUuids(MinecraftServer srv) {
        Set<UUID> uuids = new HashSet<>();
        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            uuids.add(sp.getUUID());
        }
        return uuids;
    }

    /**
     * 更新本服所有在线玩家客户端里的对端 Tab 显示
     */
    private void updateRemoteTab() {
        MinecraftServer srv = this.server;
        if (srv == null) return;

        Set<UUID> localUuids = getLocalPlayerUuids(srv);
        List<TabPlayerEntry> effectiveRemote = new ArrayList<>();
        for (TabPlayerEntry rp : remotePlayers) {
            if (rp.getUuid() != null && !localUuids.contains(rp.getUuid())) {
                effectiveRemote.add(rp);
            }
        }

        // 如果对端未开或没有在线玩家，清空对端条目（本服 Tab 保持原样）
        if (effectiveRemote.isEmpty()) {
            clearRemoteTab();
            return;
        }

        Set<UUID> currentUuids = new HashSet<>();
        for (TabPlayerEntry rp : effectiveRemote) {
            currentUuids.add(rp.getUuid());
        }

        // 找出需要移除的旧条目（严格排除本服当前在线玩家，防止 Transfer 瞬间误删自己）
        List<UUID> toRemove = new ArrayList<>();
        synchronized (lastSentRemoteUuids) {
            for (UUID oldId : lastSentRemoteUuids) {
                if (!currentUuids.contains(oldId) && !localUuids.contains(oldId)) {
                    toRemove.add(oldId);
                }
            }
        }

        if (!toRemove.isEmpty()) {
            ClientboundPlayerInfoRemovePacket removePacket = new ClientboundPlayerInfoRemovePacket(toRemove);
            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                sp.connection.send(removePacket);
            }
        }

        ClientboundPlayerInfoUpdatePacket addPacket = buildRemoteUpdatePacket(effectiveRemote);
        if (addPacket != null) {
            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                sp.connection.send(addPacket);
            }
        }

        synchronized (lastSentRemoteUuids) {
            lastSentRemoteUuids.clear();
            lastSentRemoteUuids.addAll(currentUuids);
        }
    }

    /**
     * 单独向新进服的玩家推送当前的对端列表
     */
    private void sendRemoteListToPlayer(ServerPlayer target) {
        MinecraftServer srv = this.server;
        if (srv == null || remotePlayers.isEmpty() || target == null || target.connection == null) return;

        Set<UUID> localUuids = getLocalPlayerUuids(srv);
        List<TabPlayerEntry> effectiveRemote = new ArrayList<>();
        for (TabPlayerEntry rp : remotePlayers) {
            if (rp.getUuid() != null && !localUuids.contains(rp.getUuid())) {
                effectiveRemote.add(rp);
            }
        }
        if (effectiveRemote.isEmpty()) return;

        ClientboundPlayerInfoUpdatePacket addPacket = buildRemoteUpdatePacket(effectiveRemote);
        if (addPacket != null) {
            target.connection.send(addPacket);
        }
    }

    /**
     * 清理所有客户端内的对端玩家（绝不移除本服在线玩家）
     */
    private void clearRemoteTab() {
        if (lastSentRemoteUuids.isEmpty()) return;

        MinecraftServer srv = this.server;
        if (srv != null) {
            Set<UUID> localUuids = getLocalPlayerUuids(srv);
            List<UUID> removeList = new ArrayList<>();
            synchronized (lastSentRemoteUuids) {
                for (UUID id : lastSentRemoteUuids) {
                    if (!localUuids.contains(id)) {
                        removeList.add(id);
                    }
                }
            }
            if (!removeList.isEmpty()) {
                ClientboundPlayerInfoRemovePacket removePacket = new ClientboundPlayerInfoRemovePacket(removeList);
                for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                    sp.connection.send(removePacket);
                }
            }
        }
        lastSentRemoteUuids.clear();
    }

    private ClientboundPlayerInfoUpdatePacket buildRemoteUpdatePacket(List<TabPlayerEntry> effectiveRemote) {
        boolean isMirror = MirrorConfig.isMirrorInstance();
        String prefix = isMirror ? "§8[主服] §7" : "§8[镜像服] §7";

        List<ClientboundPlayerInfoUpdatePacket.Entry> allEntries = new ArrayList<>(effectiveRemote.size());

        // 对端玩家 Entries (listOrder = -1 位于本服玩家(0)下方)
        for (TabPlayerEntry rp : effectiveRemote) {
            allEntries.add(createPlayerEntry(
                    rp.getUuid(),
                    rp.getName(),
                    rp.getSkinValue(),
                    rp.getSkinSignature(),
                    true,
                    -1,
                    rp.getLatency(),
                    Component.literal(prefix + rp.getName())
            ));
        }

        return buildUpdatePacket(TAB_ACTIONS, allEntries);
    }

    /**
     * 辅助构造 ClientboundPlayerInfoUpdatePacket.Entry
     */
    private ClientboundPlayerInfoUpdatePacket.Entry createPlayerEntry(
            UUID uuid,
            String name,
            String skinValue,
            String skinSignature,
            boolean showHat,
            int listOrder,
            int latency,
            Component displayName
    ) {
        Multimap<String, Property> multiMap = LinkedHashMultimap.create();
        if (skinValue != null) {
            multiMap.put("textures", new Property("textures", skinValue, skinSignature));
        }
        PropertyMap propertyMap = new PropertyMap(multiMap);
        GameProfile profile = new GameProfile(uuid, name, propertyMap);

        return new ClientboundPlayerInfoUpdatePacket.Entry(
                uuid,
                profile,
                true,
                latency,
                GameType.SURVIVAL,
                displayName,
                showHat,
                listOrder,
                null
        );
    }

    /**
     * 通过反射安全实例化 ClientboundPlayerInfoUpdatePacket
     */
    private ClientboundPlayerInfoUpdatePacket buildUpdatePacket(
            EnumSet<ClientboundPlayerInfoUpdatePacket.Action> actions,
            List<ClientboundPlayerInfoUpdatePacket.Entry> entries
    ) {
        try {
            var dummyPacket = new ClientboundPlayerInfoUpdatePacket(actions, Collections.emptyList());

            Field f = entriesField;
            if (f == null) {
                f = ClientboundPlayerInfoUpdatePacket.class.getDeclaredField("entries");
                f.setAccessible(true);
                entriesField = f;
            }
            f.set(dummyPacket, entries);

            return dummyPacket;
        } catch (Exception e) {
            LOGGER.error("[TabSyncManager] Failed to construct ClientboundPlayerInfoUpdatePacket via reflection", e);
            return null;
        }
    }
}
