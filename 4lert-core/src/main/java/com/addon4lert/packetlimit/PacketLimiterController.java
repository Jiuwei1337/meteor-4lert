package com.addon4lert.packetlimit;

import com.addon4lert.modules.PacketLimiterModule;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChatAckPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket;
import net.minecraft.network.protocol.game.ServerboundChatPacket;
import net.minecraft.network.protocol.game.ServerboundChatSessionUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import com.addon4lert.util.PacketTpEngine;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPaddleBoatPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

public final class PacketLimiterController {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-packetlimit");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("4lert");
    private static final Path PROFILES_FILE = CONFIG_DIR.resolve("packet_limits.json");

    private static final int DEFAULT_AVG_WINDOW_SECONDS = 7;
    private static final long PEAK_LOOKBACK_MS = 3000L;
    private static final long MAX_QUEUE_AGE_MS = 250L;
    private static final long MAX_CONTAINER_CLICK_QUEUE_AGE_MS = 1200L;

    // Lock-free sliding bucketed counters:
    // - Burst (50ms): 8 x 10ms buckets (6 buckets = 50ms~60ms, conservative)
    // - 1s window: 16 x 100ms buckets (11 buckets = 1.0s~1.1s, conservative)
    // - Avg window (up to 15s): 32 x 500ms buckets (2 * winSec + 1 buckets, conservative)
    private static final long BURST_BUCKET_MS = 10L;
    private static final int BURST_SLOTS = 8;
    private static final int BURST_MASK = BURST_SLOTS - 1;
    private static final long ONE_SEC_BUCKET_MS = 100L;
    private static final int ONE_SEC_SLOTS = 16;
    private static final int ONE_SEC_MASK = ONE_SEC_SLOTS - 1;
    private static final long WIN_BUCKET_MS = 500L;
    private static final int WIN_SLOTS = 32;
    private static final int WIN_MASK = WIN_SLOTS - 1;
    private static final long COUNT_MASK = (1L << 20) - 1L;
    private static final long START_MONO_NS = System.nanoTime();

    private static final AtomicLongArray BUCKETS_BURST = new AtomicLongArray(BURST_SLOTS);
    private static final AtomicLongArray BUCKETS_1S = new AtomicLongArray(ONE_SEC_SLOTS);
    private static final AtomicLongArray BUCKETS_WIN = new AtomicLongArray(WIN_SLOTS);
    private static final AtomicLong PEAK_1S_STATE = new AtomicLong(0L);

    private static final String[] NON_PACKET_KICK_TOKENS = {
            "server closed", "server is restarting", "restarting", "maintenance",
            "banned", "blacklist", "not white-listed", "not whitelisted", "whitelist",
            "another location", "logged in from another", "timed out",
            "outdated client", "outdated server", "idle", "afk", "server full", "invalid player",
            "invalid move", "invalid_player_movement", "moved too quickly", "moved wrongly",
            "flying is not enabled", "floating too long", "illegal stance", "illegal position"
    };

    private static final String[] PACKET_KICK_TOKENS = {
            "too many packet", "too many", "packet", "spam", "rate", "limit", "flood", "exceed"
    };

    // Profile metadata lock (never held on packet hot-path) & separate disk I/O lock
    private static final Object PROFILE_LOCK = new Object();
    private static final Object PROFILE_IO_LOCK = new Object();

    private static final ThreadLocal<Boolean> BYPASS_LIMITER = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> INJECTING_TICK_END = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final AtomicBoolean SENT_MOVE_SINCE_TICK_END = new AtomicBoolean(false);

    private static final Map<String, ServerProfile> PROFILES = new HashMap<>();
    private static volatile boolean profilesLoaded = false;

    private static final ConcurrentLinkedDeque<QueuedPacket> PACKET_QUEUE = new ConcurrentLinkedDeque<>();
    private static final AtomicInteger QUEUE_SIZE = new AtomicInteger(0);
    private static final AtomicLong SESSION_DROPPED_COUNT = new AtomicLong(0L);
    private static volatile boolean kickRecordedThisSession = false;

    private static volatile String lastActiveServerKey = "global";
    private static volatile String cachedRawServerIp = null;
    private static volatile String cachedNormalizedServerKey = null;
    private static volatile String cachedLimitKey = null;
    private static volatile int cachedProfileSafeLimit = 0;
    private static volatile boolean cachedProfileManualOverride = false;

    private static final ClassValue<Boolean> PROTECTED_PACKET_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return ServerboundClientTickEndPacket.class.isAssignableFrom(type)
                    || ServerboundPlayerInputPacket.class.isAssignableFrom(type)
                    || ServerboundKeepAlivePacket.class.isAssignableFrom(type)
                    || ServerboundPongPacket.class.isAssignableFrom(type)
                    || ServerboundAcceptTeleportationPacket.class.isAssignableFrom(type)
                    || ServerboundSetCarriedItemPacket.class.isAssignableFrom(type)
                    || ServerboundContainerClosePacket.class.isAssignableFrom(type)
                    || ServerboundChunkBatchReceivedPacket.class.isAssignableFrom(type)
                    || ServerboundPlayerLoadedPacket.class.isAssignableFrom(type)
                    || ServerboundClientInformationPacket.class.isAssignableFrom(type)
                    || ServerboundClientCommandPacket.class.isAssignableFrom(type)
                    || ServerboundResourcePackPacket.class.isAssignableFrom(type)
                    || ServerboundCustomPayloadPacket.class.isAssignableFrom(type)
                    || ServerboundConfigurationAcknowledgedPacket.class.isAssignableFrom(type)
                    || ServerboundCustomClickActionPacket.class.isAssignableFrom(type)
                    || ServerboundChatAckPacket.class.isAssignableFrom(type)
                    || ServerboundChatSessionUpdatePacket.class.isAssignableFrom(type)
                    || ServerboundChatPacket.class.isAssignableFrom(type)
                    || ServerboundChatCommandPacket.class.isAssignableFrom(type)
                    || ServerboundChatCommandSignedPacket.class.isAssignableFrom(type)
                    || ServerboundPlayerAbilitiesPacket.class.isAssignableFrom(type)
                    || ServerboundMoveVehiclePacket.class.isAssignableFrom(type)
                    || ServerboundPaddleBoatPacket.class.isAssignableFrom(type);
        }
    };

    private record QueuedPacket(
            Connection connection,
            Packet<?> packet,
            ChannelFutureListener listener,
            boolean flush,
            long enqueuedAtMs
    ) {}

    public static final class ServerProfile {
        public int upperBoundPps = 0;
        public int safeLimitPps = 0;
        public boolean manualOverride = false;
        public int kickCount = 0;
        public int lastKickPps = 0;
        public double lastKick5sAvgPps = 0.0;
        public String lastKickReason = "";
        public long lastKickTimeMs = 0L;
        public transient boolean pendingJoinNotice = false;
    }

    private PacketLimiterController() {}

    private static long nowMonoMs() {
        return (System.nanoTime() - START_MONO_NS) / 1_000_000L;
    }

    private static void incrementBucket(AtomicLongArray arr, int mask, long bucketId) {
        int idx = (int) (bucketId & mask);
        while (true) {
            long cur = arr.get(idx);
            long curId = cur >>> 20;
            long next;
            if (curId == bucketId) {
                long cnt = Math.min(COUNT_MASK, (cur & COUNT_MASK) + 1L);
                next = (bucketId << 20) | cnt;
            } else if (curId < bucketId) {
                next = (bucketId << 20) | 1L;
            } else {
                // Another thread already advanced this slot slightly ahead
                long cnt = Math.min(COUNT_MASK, (cur & COUNT_MASK) + 1L);
                next = (curId << 20) | cnt;
            }
            if (arr.compareAndSet(idx, cur, next)) {
                return;
            }
        }
    }

    private static int sumBuckets(AtomicLongArray arr, int mask, long curBucketId, int windowBuckets) {
        long minBucketId = curBucketId - windowBuckets + 1L;
        int sum = 0;
        for (int i = 0; i < windowBuckets; i++) {
            long bid = curBucketId - i;
            if (bid < minBucketId) break;
            long val = arr.get((int) (bid & mask));
            if ((val >>> 20) == bid) {
                sum += (int) (val & COUNT_MASK);
            }
        }
        return sum;
    }

    private static void resetBuckets() {
        for (int i = 0; i < BURST_SLOTS; i++) BUCKETS_BURST.set(i, 0L);
        for (int i = 0; i < ONE_SEC_SLOTS; i++) BUCKETS_1S.set(i, 0L);
        for (int i = 0; i < WIN_SLOTS; i++) BUCKETS_WIN.set(i, 0L);
        PEAK_1S_STATE.set(0L);
    }

    private static void recordSentLockFree(long now) {
        long burstId = now / BURST_BUCKET_MS;
        long secId = now / ONE_SEC_BUCKET_MS;
        long winId = now / WIN_BUCKET_MS;
        incrementBucket(BUCKETS_BURST, BURST_MASK, burstId);
        incrementBucket(BUCKETS_1S, ONE_SEC_MASK, secId);
        incrementBucket(BUCKETS_WIN, WIN_MASK, winId);

        int pps1s = sumBuckets(BUCKETS_1S, ONE_SEC_MASK, secId, 11);
        updatePeak1sLockFree(now, pps1s);
    }

    private static void updatePeak1sLockFree(long now, int pps1s) {
        while (true) {
            long cur = PEAK_1S_STATE.get();
            long ts = cur >>> 20;
            int val = (int) (cur & COUNT_MASK);
            if (now - ts <= PEAK_LOOKBACK_MS && pps1s <= val) {
                return;
            }
            long next = (Math.max(0L, now) << 20) | Math.min(COUNT_MASK, pps1s);
            if (PEAK_1S_STATE.compareAndSet(cur, next)) {
                return;
            }
        }
    }

    private static int getRecentPeak1sPpsLockFree(long now) {
        int cur1s = sumBuckets(BUCKETS_1S, ONE_SEC_MASK, now / ONE_SEC_BUCKET_MS, 11);
        long packed = PEAK_1S_STATE.get();
        long ts = packed >>> 20;
        if (now - ts <= PEAK_LOOKBACK_MS) {
            int val = (int) (packed & COUNT_MASK);
            if (val > cur1s) return val;
        }
        return cur1s;
    }

    public static void ensureLoaded() {
        if (profilesLoaded) return;
        synchronized (PROFILE_IO_LOCK) {
            if (profilesLoaded) return;
            Map<String, ServerProfile> loaded = null;
            try {
                if (Files.exists(PROFILES_FILE)) {
                    String json = Files.readString(PROFILES_FILE, StandardCharsets.UTF_8);
                    Type mapType = new TypeToken<Map<String, ServerProfile>>() {}.getType();
                    loaded = GSON.fromJson(json, mapType);
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to load packet limit profiles", e);
            }
            boolean sanitizeSaveNeeded = false;
            synchronized (PROFILE_LOCK) {
                if (!profilesLoaded) {
                    if (loaded != null) {
                        PROFILES.clear();
                        for (Map.Entry<String, ServerProfile> entry : loaded.entrySet()) {
                            if (entry.getKey() != null && entry.getValue() != null) {
                                ServerProfile p = entry.getValue();
                                if (!p.manualOverride && p.safeLimitPps > 0
                                        && !matchesKickFilter(p.lastKickReason, PacketLimiterModule.KickFilter.KeywordOnly)) {
                                    p.safeLimitPps = 0;
                                    p.upperBoundPps = 0;
                                    p.pendingJoinNotice = false;
                                    sanitizeSaveNeeded = true;
                                }
                                PROFILES.put(entry.getKey(), p);
                            }
                        }
                    }
                    profilesLoaded = true;
                    refreshProfileCacheLocked(resolveCurrentServerKey());
                }
            }
            if (sanitizeSaveNeeded) {
                saveProfiles();
            }
        }
    }

    public static void saveProfiles() {
        String jsonSnapshot;
        synchronized (PROFILE_LOCK) {
            if (!profilesLoaded) return;
            jsonSnapshot = GSON.toJson(PROFILES);
        }
        writeProfilesSnapshot(jsonSnapshot);
    }

    private static void writeProfilesSnapshot(String jsonSnapshot) {
        synchronized (PROFILE_IO_LOCK) {
            try {
                Files.createDirectories(CONFIG_DIR);
                Path tmp = CONFIG_DIR.resolve("packet_limits.json.tmp");
                Files.writeString(tmp, jsonSnapshot, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, PROFILES_FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception atomicEx) {
                    Files.move(tmp, PROFILES_FILE, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to save packet limit profiles", e);
            }
        }
    }

    public static String resolveCurrentServerKey() {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod != null && !mod.isPerServerProfile()) {
            return "global";
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            if (mc.isLocalServer()) {
                return "singleplayer";
            }
            ServerData data = mc.getCurrentServer();
            if (data != null && data.ip != null && !data.ip.isBlank()) {
                String rawIp = data.ip;
                if (rawIp.equals(cachedRawServerIp) && cachedNormalizedServerKey != null) {
                    lastActiveServerKey = cachedNormalizedServerKey;
                    return cachedNormalizedServerKey;
                }
                String key = rawIp.trim().toLowerCase(Locale.ROOT);
                cachedRawServerIp = rawIp;
                cachedNormalizedServerKey = key;
                lastActiveServerKey = key;
                return key;
            }
        }
        return lastActiveServerKey != null ? lastActiveServerKey : "global";
    }

    private static void refreshProfileCacheLocked(String key) {
        ServerProfile profile = PROFILES.get(key);
        cachedLimitKey = key;
        cachedProfileSafeLimit = profile != null ? profile.safeLimitPps : 0;
        cachedProfileManualOverride = profile != null && profile.manualOverride;
    }

    private static ServerProfile getOrCreateProfileLocked(String key) {
        return PROFILES.computeIfAbsent(key, k -> new ServerProfile());
    }

    public static ServerProfile getCurrentProfileSnapshot() {
        ensureLoaded();
        synchronized (PROFILE_LOCK) {
            String key = resolveCurrentServerKey();
            ServerProfile src = PROFILES.get(key);
            ServerProfile copy = new ServerProfile();
            if (src != null) {
                copy.upperBoundPps = src.upperBoundPps;
                copy.safeLimitPps = src.safeLimitPps;
                copy.manualOverride = src.manualOverride;
                copy.kickCount = src.kickCount;
                copy.lastKickPps = src.lastKickPps;
                copy.lastKick5sAvgPps = src.lastKick5sAvgPps;
                copy.lastKickReason = src.lastKickReason;
                copy.lastKickTimeMs = src.lastKickTimeMs;
                copy.pendingJoinNotice = src.pendingJoinNotice;
            }
            return copy;
        }
    }

    /**
     * Lock-free, zero-allocation hot path executed for every outgoing packet.
     */
    public static boolean onOutgoingPacket(Connection connection, Packet<?> packet, ChannelFutureListener listener, boolean flush) {
        if (connection == null || packet == null) return true;
        if (connection.getSending() != PacketFlow.SERVERBOUND) return true;
        if (!(connection.getPacketListener() instanceof ClientPacketListener)) return true;
        if (!connection.isConnected()) return true;

        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        Minecraft mc = Minecraft.getInstance();
        boolean trackAndLimit = mod != null && mod.isActive()
                && (!mod.isIgnoreSingleplayer() || mc == null || !mc.isLocalServer());

        if (Boolean.TRUE.equals(INJECTING_TICK_END.get())) {
            if (trackAndLimit) {
                recordSentLockFree(nowMonoMs());
            }
            return true;
        }

        boolean needInjectTickEnd = false;
        // MC 26.3+ vanilla ServerGamePacketListenerImpl unconditionally kicks if two
        // MovePlayerPackets with hasPosition() arrive without ClientTickEnd between them.
        boolean grimFraming = true;
        if (!grimFraming) {
            SENT_MOVE_SINCE_TICK_END.set(false);
        }
        if (trackAndLimit) {
            long now = nowMonoMs();
            if (Boolean.TRUE.equals(BYPASS_LIMITER.get())) {
                recordSentLockFree(now);
                needInjectTickEnd = grimFraming && updateTickEndFramingLockFree(packet);
            } else {
                int outcome = evaluateRateLimitAndFraming(connection, packet, listener, flush, mod, now, grimFraming);
                if (outcome == 0) {
                    return false;
                }
                needInjectTickEnd = (outcome == 2);
            }
        } else if (grimFraming && (packet instanceof ServerboundClientTickEndPacket || packet instanceof ServerboundMovePlayerPacket)) {
            needInjectTickEnd = updateTickEndFramingLockFree(packet);
        }

        if (needInjectTickEnd) {
            INJECTING_TICK_END.set(Boolean.TRUE);
            try {
                connection.send(ServerboundClientTickEndPacket.INSTANCE, null, false);
            } finally {
                INJECTING_TICK_END.set(Boolean.FALSE);
            }
        }
        return true;
    }

    private static boolean updateTickEndFramingLockFree(Packet<?> packet) {
        if (packet instanceof ServerboundClientTickEndPacket) {
            SENT_MOVE_SINCE_TICK_END.set(false);
            return false;
        }
        if (packet instanceof ServerboundMovePlayerPacket movePkt && movePkt.hasPosition()) {
            return SENT_MOVE_SINCE_TICK_END.getAndSet(true);
        }
        return false;
    }

    // Returns 0 = blocked/queued, 1 = allowed, 2 = allowed + inject ClientTickEnd first
    private static int evaluateRateLimitAndFraming(
            Connection connection,
            Packet<?> packet,
            ChannelFutureListener listener,
            boolean flush,
            PacketLimiterModule mod,
            long now,
            boolean grimFraming
    ) {
        if (invalidatesQueuedActions(packet) && QUEUE_SIZE.get() > 0) {
            clearQueue();
        }

        if (isProtocolProtectedPacket(packet, mod)) {
            recordSentLockFree(now);
            return (grimFraming && updateTickEndFramingLockFree(packet)) ? 2 : 1;
        }

        int effectiveLimit = getEffectiveLimitPpsFast(mod);
        if (effectiveLimit > 0 && mod.isEnforceLimit()) {
            int wireCost = (grimFraming && packet instanceof ServerboundMovePlayerPacket movePkt && movePkt.hasPosition()
                    && SENT_MOVE_SINCE_TICK_END.get()) ? 2 : 1;
            boolean underWindowBudget = canSendMoreLockFree(effectiveLimit, mod, now, wireCost);
            if (underWindowBudget && QUEUE_SIZE.get() == 0) {
                recordSentLockFree(now);
                return (grimFraming && updateTickEndFramingLockFree(packet)) ? 2 : 1;
            }
            // Never bare-drop ServerboundContainerClickPacket because client already mutated local slots/carried item
            if (packet instanceof ServerboundContainerClickPacket) {
                int clickQueueCap = Math.max(192, mod.getMaxQueueSize());
                if (QUEUE_SIZE.get() < clickQueueCap) {
                    PACKET_QUEUE.addLast(new QueuedPacket(connection, packet, listener, flush, now));
                    QUEUE_SIZE.incrementAndGet();
                    return 0;
                }
                recordSentLockFree(now);
                return 1;
            }
            if (mod.getLimitMode() == PacketLimiterModule.LimitMode.Drop) {
                SESSION_DROPPED_COUNT.incrementAndGet();
                return 0;
            }
            if (packet instanceof ServerboundMovePlayerPacket) {
                SESSION_DROPPED_COUNT.incrementAndGet();
                return 0;
            }
            int maxQueue = mod.getMaxQueueSize();
            if (QUEUE_SIZE.get() < maxQueue) {
                PACKET_QUEUE.addLast(new QueuedPacket(connection, packet, listener, flush, now));
                QUEUE_SIZE.incrementAndGet();
            } else {
                SESSION_DROPPED_COUNT.incrementAndGet();
            }
            return 0;
        }

        recordSentLockFree(now);
        return (grimFraming && updateTickEndFramingLockFree(packet)) ? 2 : 1;
    }

    public static void onClientTickStart() {
        if (QUEUE_SIZE.get() <= 0) return;

        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod == null || !mod.isActive()) {
            clearQueue();
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        while (true) {
            long now = nowMonoMs();
            while (true) {
                QueuedPacket head = PACKET_QUEUE.peekFirst();
                if (head == null) {
                    QUEUE_SIZE.set(0);
                    return;
                }
                boolean isClick = head.packet() instanceof ServerboundContainerClickPacket;
                long maxAge = isClick ? MAX_CONTAINER_CLICK_QUEUE_AGE_MS : MAX_QUEUE_AGE_MS;
                if (now - head.enqueuedAtMs() <= maxAge) {
                    break;
                }
                if (isClick && isContainerClickStillOpen(mc, (ServerboundContainerClickPacket) head.packet())) {
                    // Keep still-open container click intact instead of dropping and creating ghost items
                    break;
                }
                if (PACKET_QUEUE.removeFirstOccurrence(head)) {
                    QUEUE_SIZE.decrementAndGet();
                    SESSION_DROPPED_COUNT.incrementAndGet();
                }
            }

            int effectiveLimit = getEffectiveLimitPpsFast(mod);
            if (mod.isEnforceLimit() && effectiveLimit > 0 && !canSendMoreLockFree(effectiveLimit, mod, now)) {
                return;
            }

            QueuedPacket next = PACKET_QUEUE.pollFirst();
            if (next == null) {
                QUEUE_SIZE.set(0);
                return;
            }
            QUEUE_SIZE.decrementAndGet();

            if (!next.connection().isConnected() || !(next.connection().getPacketListener() instanceof ClientPacketListener)) {
                clearQueue();
                return;
            }

            BYPASS_LIMITER.set(Boolean.TRUE);
            try {
                next.connection().send(next.packet(), next.listener(), next.flush());
            } catch (Exception e) {
                LOGGER.debug("Failed to flush queued packet", e);
            } finally {
                BYPASS_LIMITER.set(Boolean.FALSE);
            }
        }
    }

    private static boolean isContainerClickStillOpen(Minecraft mc, ServerboundContainerClickPacket pkt) {
        return mc != null && mc.player != null && mc.player.containerMenu != null
                && mc.player.containerMenu.containerId == pkt.containerId();
    }

    /**
     * Called on server position setback (ClientboundPlayerPositionPacket) to discard stale non-container actions.
     */
    public static void onSetback() {
        clearNonContainerQueueOnSetback();
    }

    /**
     * Closes any post-tick movement packet sent after vanilla Minecraft.tick() emitted ClientTickEnd
     * (e.g. END_CLIENT_TICK or TickEvent.Post handlers) so the server always has receivedPositionThisTick = false
     * before the next client tick's movement packet arrives.
     */
    public static void flushPostTickEndIfNeeded(Minecraft mc) {
        if (SENT_MOVE_SINCE_TICK_END.get() && mc != null && mc.getConnection() != null
                && mc.getConnection().getConnection().isConnected()) {
            mc.getConnection().send(ServerboundClientTickEndPacket.INSTANCE);
        }
    }

    public static void clearNonContainerQueueOnSetback() {
        if (QUEUE_SIZE.get() <= 0 && PACKET_QUEUE.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        int retained = 0;
        int dropped = 0;
        int scanLimit = PACKET_QUEUE.size();
        java.util.ArrayList<QueuedPacket> kept = null;
        for (int i = 0; i < scanLimit; i++) {
            QueuedPacket qp = PACKET_QUEUE.pollFirst();
            if (qp == null) break;
            if (qp.packet() instanceof ServerboundContainerClickPacket clickPkt && isContainerClickStillOpen(mc, clickPkt)) {
                if (kept == null) kept = new java.util.ArrayList<>();
                kept.add(qp);
                retained++;
            } else {
                dropped++;
            }
        }
        if (kept != null) {
            for (int i = kept.size() - 1; i >= 0; i--) {
                PACKET_QUEUE.addFirst(kept.get(i));
            }
        }
        QUEUE_SIZE.set(PACKET_QUEUE.size());
        if (dropped > 0) {
            SESSION_DROPPED_COUNT.addAndGet(dropped);
        }
        if (retained == 0 && PACKET_QUEUE.isEmpty()) {
            QUEUE_SIZE.set(0);
        }
    }

    public static void onServerDisconnectPacket(Component reasonComponent) {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod == null || !mod.isActive() || !mod.isAutoDetectKick()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mod.isIgnoreSingleplayer() && mc != null && mc.isLocalServer()) return;

        if (kickRecordedThisSession) return;
        ensureLoaded();

        String reasonStr = reasonComponent != null ? reasonComponent.getString() : "";
        String jsonSnapshot = null;

        synchronized (PROFILE_LOCK) {
            if (kickRecordedThisSession) return;
            kickRecordedThisSession = true;

            long now = nowMonoMs();
            int peak1s = getRecentPeak1sPpsLockFree(now);
            double avg5s = get5sAvgPpsLockFree(now);
            int avgWinCeil = (int) Math.ceil(avg5s);
            int observedPps = Math.max(peak1s, avgWinCeil);

            if (observedPps < mod.getMinDetectPps()) {
                LOGGER.info("[PacketLimiter] Ignoring disconnect (peak={} pps < minDetect={}): {}",
                        observedPps, mod.getMinDetectPps(), reasonStr);
                return;
            }
            if (!matchesKickFilter(reasonStr, mod.getKickFilter())) {
                LOGGER.info("[PacketLimiter] Ignoring non-packet disconnect (reason='{}', peak={} pps)",
                        reasonStr, observedPps);
                return;
            }

            String serverKey = resolveCurrentServerKey();
            ServerProfile profile = getOrCreateProfileLocked(serverKey);
            double margin = mod.getSafetyMarginPct() / 100.0;
            double stepDown = mod.getStepDownPct() / 100.0;
            int floor = mod.getMinLimitFloor();
            int oldLimit = profile.safeLimitPps;
            int newLimit;

            // Paper kicks on the sustained window average (default 7s), not brief 1s bursts.
            int kickRateForCap = avgWinCeil >= mod.getMinDetectPps() ? avgWinCeil : observedPps;
            int activeSlider = mod.getAvg5sLimitPps();
            if (profile.safeLimitPps <= 0) {
                int baseUpper = activeSlider > 0 ? Math.min(kickRateForCap, activeSlider) : kickRateForCap;
                profile.upperBoundPps = baseUpper;
                int computed = (int) Math.floor(baseUpper * (1.0 - margin));
                if (computed >= baseUpper) computed = baseUpper - 1;
                newLimit = Math.max(floor, computed);
            } else {
                int effectiveUpper = Math.min(kickRateForCap, oldLimit);
                profile.upperBoundPps = profile.upperBoundPps <= 0
                        ? effectiveUpper
                        : Math.min(profile.upperBoundPps, effectiveUpper);

                int fromUpper = (int) Math.floor(profile.upperBoundPps * (1.0 - margin));
                if (fromUpper >= profile.upperBoundPps) fromUpper = profile.upperBoundPps - 1;

                int steppedDown = (int) Math.floor(oldLimit * (1.0 - stepDown));
                if (steppedDown >= oldLimit) steppedDown = oldLimit - 1;

                newLimit = Math.max(floor, Math.min(fromUpper, steppedDown));
            }

            profile.safeLimitPps = newLimit;
            profile.manualOverride = false;
            profile.kickCount++;
            profile.lastKickPps = observedPps;
            profile.lastKick5sAvgPps = Math.round(avg5s * 10.0) / 10.0;
            profile.lastKickReason = reasonStr;
            profile.lastKickTimeMs = System.currentTimeMillis();
            profile.pendingJoinNotice = true;
            refreshProfileCacheLocked(serverKey);
            jsonSnapshot = GSON.toJson(PROFILES);

            LOGGER.info("[PacketLimiter] Kick #{} on '{}' | observed={} pps (5s avg={}) | upperBound={} pps | safeLimit: {} -> {} pps | reason='{}'",
                    profile.kickCount, serverKey, observedPps, profile.lastKick5sAvgPps,
                    profile.upperBoundPps, oldLimit, newLimit, reasonStr);
        }

        if (jsonSnapshot != null) {
            writeProfilesSnapshot(jsonSnapshot);
        }
    }

    public static void onJoinServer() {
        ensureLoaded();
        String noticeMsg = null;
        synchronized (PROFILE_LOCK) {
            kickRecordedThisSession = false;
            SENT_MOVE_SINCE_TICK_END.set(false);
            SESSION_DROPPED_COUNT.set(0L);
            clearQueue();
            resetBuckets();

            String serverKey = resolveCurrentServerKey();
            refreshProfileCacheLocked(serverKey);
            ServerProfile profile = PROFILES.get(serverKey);
            PacketLimiterModule mod = PacketLimiterModule.getInstance();
            if (profile != null && profile.pendingJoinNotice && mod != null && mod.isActive() && mod.isShowNotifications()) {
                profile.pendingJoinNotice = false;
                noticeMsg = String.format(
                        "[PacketLimiter] Kick #%d detected at %d pps (5s avg %.1f) -> limit narrowed to %d pps (upper bound: %d pps)",
                        profile.kickCount, profile.lastKickPps, profile.lastKick5sAvgPps,
                        profile.safeLimitPps, profile.upperBoundPps);
            }
        }
        if (noticeMsg != null) {
            String finalMsg = noticeMsg;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(() -> {
                    if (mc.player != null) {
                        mc.player.sendSystemMessage(Component.literal(finalMsg));
                    }
                });
            }
        }
    }

    public static void onDisconnect() {
        clearQueue();
        resetBuckets();
        kickRecordedThisSession = false;
        SENT_MOVE_SINCE_TICK_END.set(false);
    }

    public static void clearQueue() {
        if (QUEUE_SIZE.get() <= 0 && PACKET_QUEUE.isEmpty()) return;
        int dropped = 0;
        while (PACKET_QUEUE.pollFirst() != null) {
            dropped++;
        }
        QUEUE_SIZE.set(0);
        if (dropped > 0) {
            SESSION_DROPPED_COUNT.addAndGet(dropped);
        }
    }

    public static void onSliderLimitChanged(int newSliderPps) {
        if (!profilesLoaded) return;
        String jsonSnapshot = null;
        synchronized (PROFILE_LOCK) {
            String key = resolveCurrentServerKey();
            ServerProfile profile = PROFILES.get(key);
            if (profile != null && (profile.safeLimitPps > 0 || profile.manualOverride)) {
                profile.safeLimitPps = 0;
                profile.upperBoundPps = 0;
                profile.manualOverride = false;
                profile.pendingJoinNotice = false;
                refreshProfileCacheLocked(key);
                jsonSnapshot = GSON.toJson(PROFILES);
            }
        }
        if (jsonSnapshot != null) {
            writeProfilesSnapshot(jsonSnapshot);
        }
    }

    public static void setProfileLimit(String serverKey, int pps) {
        ensureLoaded();
        String jsonSnapshot;
        synchronized (PROFILE_LOCK) {
            ServerProfile profile = getOrCreateProfileLocked(serverKey);
            profile.safeLimitPps = Math.max(0, pps);
            profile.manualOverride = pps > 0;
            if (pps > 0 && (profile.upperBoundPps <= 0 || profile.upperBoundPps < pps)) {
                profile.upperBoundPps = pps;
            }
            profile.pendingJoinNotice = false;
            refreshProfileCacheLocked(resolveCurrentServerKey());
            jsonSnapshot = GSON.toJson(PROFILES);
        }
        writeProfilesSnapshot(jsonSnapshot);
    }

    public static boolean resetProfile(String serverKey) {
        ensureLoaded();
        String jsonSnapshot = null;
        boolean removed;
        synchronized (PROFILE_LOCK) {
            removed = PROFILES.remove(serverKey) != null;
            if (removed) {
                refreshProfileCacheLocked(resolveCurrentServerKey());
                jsonSnapshot = GSON.toJson(PROFILES);
            }
        }
        if (jsonSnapshot != null) {
            writeProfilesSnapshot(jsonSnapshot);
        }
        return removed;
    }

    public static int resetAllProfiles() {
        ensureLoaded();
        String jsonSnapshot;
        int count;
        synchronized (PROFILE_LOCK) {
            count = PROFILES.size();
            PROFILES.clear();
            cachedProfileSafeLimit = 0;
            cachedProfileManualOverride = false;
            jsonSnapshot = GSON.toJson(PROFILES);
        }
        writeProfilesSnapshot(jsonSnapshot);
        return count;
    }

    public static int getCurrent1sPps() {
        long now = nowMonoMs();
        return sumBuckets(BUCKETS_1S, ONE_SEC_MASK, now / ONE_SEC_BUCKET_MS, 11);
    }

    public static int getRecentPeak1sPps() {
        return getRecentPeak1sPpsLockFree(nowMonoMs());
    }

    public static double get5sAvgPps() {
        return get5sAvgPpsLockFree(nowMonoMs());
    }

    private static double get5sAvgPpsLockFree(long now) {
        int winSec = getAvgWindowSeconds();
        int used = sumBuckets(BUCKETS_WIN, WIN_MASK, now / WIN_BUCKET_MS, Math.min(WIN_SLOTS, winSec * 2 + 1));
        return used / (double) winSec;
    }

    /**
     * Computes a Paper-safe Timer scale factor in [0.0, 1.0] based on real wall-clock 5s/1s packet budget.
     */
    public static float getSafeTimerThrottleScale() {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod == null || !mod.isActive() || !mod.isEnforceLimit()) return 1.0F;
        Minecraft mc = Minecraft.getInstance();
        if (mod.isIgnoreSingleplayer() && mc != null && mc.isLocalServer()) return 1.0F;

        int limit5s = getEffectiveLimitPpsFast(mod);
        if (limit5s <= 0) return 1.0F;
        long now = nowMonoMs();

        int winSec = Math.max(1, mod.getAvgWindowSeconds());
        int max5s = limit5s * winSec;
        int used5s = sumBuckets(BUCKETS_WIN, WIN_MASK, now / WIN_BUCKET_MS, Math.min(WIN_SLOTS, winSec * 2 + 1));
        int burst1s = Math.max(limit5s, mod.getBurst1sLimitPps());
        int used1s = sumBuckets(BUCKETS_1S, ONE_SEC_MASK, now / ONE_SEC_BUCKET_MS, 11);

        float ratio5s = (float) used5s / (float) max5s;
        float ratio1s = (float) used1s / (float) burst1s;
        float maxRatio = Math.max(ratio5s, ratio1s);

        if (maxRatio >= 0.88F) return 0.0F;
        if (maxRatio <= 0.65F) return 1.0F;
        return (0.88F - maxRatio) / 0.23F;
    }

    public static int getAvgWindowSeconds() {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        return mod != null ? Math.max(1, mod.getAvgWindowSeconds()) : DEFAULT_AVG_WINDOW_SECONDS;
    }

    public static int getEffectiveLimitPps() {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        return mod == null ? 0 : getEffectiveLimitPpsFast(mod);
    }

    public static int getQueueSize() {
        return Math.max(0, QUEUE_SIZE.get());
    }

    public static long getSessionDroppedCount() {
        return SESSION_DROPPED_COUNT.get();
    }

    public static int getEffectiveBurst1sLimitPps() {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod == null) return 0;
        int limit5s = getEffectiveLimitPpsFast(mod);
        return limit5s <= 0 ? 0 : Math.max(limit5s, mod.getBurst1sLimitPps());
    }

    private static void ensureProfileCacheLoadedFast(String key) {
        if (key.equals(cachedLimitKey)) return;
        ensureLoaded();
        synchronized (PROFILE_LOCK) {
            refreshProfileCacheLocked(key);
        }
    }

    private static int getEffectiveLimitPpsFast(PacketLimiterModule mod) {
        String key = resolveCurrentServerKey();
        ensureProfileCacheLoadedFast(key);
        int safeLimit = cachedProfileSafeLimit;
        boolean manualOverride = cachedProfileManualOverride;
        int slider5s = mod.getAvg5sLimitPps();

        if (manualOverride && safeLimit > 0) {
            return safeLimit;
        }
        if (slider5s > 0 && safeLimit > 0) {
            return Math.min(slider5s, safeLimit);
        }
        return slider5s > 0 ? slider5s : safeLimit;
    }

    private static boolean canSendMoreLockFree(int limit5sPps, PacketLimiterModule mod, long now) {
        return canSendMoreLockFree(limit5sPps, mod, now, 1);
    }

    private static boolean canSendMoreLockFree(int limit5sPps, PacketLimiterModule mod, long now, int packetCost) {
        int cost = Math.max(1, packetCost);
        int winSec = Math.max(1, mod.getAvgWindowSeconds());
        int maxPacketsIn5s = limit5sPps * winSec;
        int usedWin = sumBuckets(BUCKETS_WIN, WIN_MASK, now / WIN_BUCKET_MS, Math.min(WIN_SLOTS, winSec * 2 + 1));
        if (usedWin + cost > maxPacketsIn5s) return false;

        int burst1sLimit = Math.max(limit5sPps, mod.getBurst1sLimitPps());
        int used1s = sumBuckets(BUCKETS_1S, ONE_SEC_MASK, now / ONE_SEC_BUCKET_MS, 11);
        if (used1s + cost > burst1sLimit) return false;

        if (mod.isSmoothBurst()) {
            int maxPerTickBurst = Math.max(10, (int) Math.ceil(burst1sLimit / 5.0));
            int used50ms = sumBuckets(BUCKETS_BURST, BURST_MASK, now / BURST_BUCKET_MS, 6);
            if (used50ms + cost > maxPerTickBurst) return false;
        }
        return true;
    }

    private static boolean invalidatesQueuedActions(Packet<?> packet) {
        return packet instanceof ServerboundAcceptTeleportationPacket
                || packet instanceof ServerboundSetCarriedItemPacket
                || packet instanceof ServerboundContainerClosePacket;
    }

    public static boolean isGrimTickEndFramingActive() {
        return true;
    }

    public static int getAvailableBurstBudget(int reserveHeadroom) {
        PacketLimiterModule mod = PacketLimiterModule.getInstance();
        if (mod == null || !mod.isActive() || !mod.isEnforceLimit()) return Integer.MAX_VALUE;
        Minecraft mc = Minecraft.getInstance();
        if (mod.isIgnoreSingleplayer() && mc != null && mc.isLocalServer()) return Integer.MAX_VALUE;

        int limit5s = getEffectiveLimitPpsFast(mod);
        if (limit5s <= 0) return Integer.MAX_VALUE;

        long now = nowMonoMs();
        int reserve = Math.max(0, reserveHeadroom);
        int winSec = Math.max(1, mod.getAvgWindowSeconds());
        int usedWin = sumBuckets(BUCKETS_WIN, WIN_MASK, now / WIN_BUCKET_MS, Math.min(WIN_SLOTS, winSec * 2 + 1));
        int remWin = (limit5s * winSec) - usedWin - reserve;

        int burst1sLimit = Math.max(limit5s, mod.getBurst1sLimitPps());
        int used1s = sumBuckets(BUCKETS_1S, ONE_SEC_MASK, now / ONE_SEC_BUCKET_MS, 11);
        int rem1s = burst1sLimit - used1s - reserve;

        int avail = Math.min(remWin, rem1s);
        if (mod.isSmoothBurst()) {
            int maxPerTickBurst = Math.max(10, (int) Math.ceil(burst1sLimit / 5.0));
            int used50ms = sumBuckets(BUCKETS_BURST, BURST_MASK, now / BURST_BUCKET_MS, 6);
            avail = Math.min(avail, maxPerTickBurst - used50ms);
        }
        avail -= Math.max(0, QUEUE_SIZE.get());
        return Math.max(0, avail);
    }

    private static boolean isProtocolProtectedPacket(Packet<?> packet, PacketLimiterModule mod) {
        if (packet instanceof ServerboundMovePlayerPacket) {
            if (PacketTpEngine.isTeleportConfirmMovePacket(packet)) return true;
            return !mod.isThrottleMovement();
        }
        if (packet instanceof ServerboundPlayerCommandPacket cmd
                && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) {
            return true;
        }
        return PROTECTED_PACKET_CACHE.get(packet.getClass());
    }

    private static boolean matchesKickFilter(String reason, PacketLimiterModule.KickFilter filter) {
        if (filter == PacketLimiterModule.KickFilter.AnyServerKick) return true;
        String lower = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        if (filter == PacketLimiterModule.KickFilter.KeywordOnly) {
            for (String token : PACKET_KICK_TOKENS) {
                if (lower.contains(token)) return true;
            }
            return false;
        }
        for (String token : NON_PACKET_KICK_TOKENS) {
            if (lower.contains(token)) return false;
        }
        return true;
    }
}
