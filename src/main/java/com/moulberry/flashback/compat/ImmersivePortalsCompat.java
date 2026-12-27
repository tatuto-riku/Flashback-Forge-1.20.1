package com.moulberry.flashback.compat;

import com.google.common.collect.BiMap;
import com.google.common.collect.HashBiMap;
import com.moulberry.flashback.Flashback;
import com.moulberry.flashback.LoaderCompat;
import com.moulberry.flashback.PacketHelper;
import com.moulberry.flashback.playback.ReplayGamePacketHandler;
import com.moulberry.flashback.playback.ReplayPlayer;
import com.moulberry.flashback.playback.ReplayServer;
import io.netty.buffer.Unpooled;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;

public final class ImmersivePortalsCompat {

    private static final ResourceLocation IPUTIL_MESSAGES = new ResourceLocation("iputil", "messages");
    private static final ResourceLocation IMM_PTL_CORE_MESSAGES = new ResourceLocation("imm_ptl_core", "messages");
    private static final Set<Integer> LOGGED_MISSING_DIM_IDS = ConcurrentHashMap.newKeySet();

    private static volatile Reflection reflection;
    private static volatile boolean unavailable;
    private static volatile int customPayloadPacketId = -1;
    private static volatile Object replayDimIdRecord;

    private ImmersivePortalsCompat() {
    }

    public static boolean isLoaded() {
        return LoaderCompat.isModLoaded("immersive_portals")
                || LoaderCompat.isModLoaded("imm_ptl_core");
    }

    private static boolean isImmersivePortalsChannel(ResourceLocation id) {
        String ns = id.getNamespace();
        return "imm_ptl".equals(ns)
                || "imm_ptl_core".equals(ns)
                || "iputil".equals(ns)
                || "q_misc_util".equals(ns);
    }

    private static boolean isTransientEffectPacket(Packet<?> packet) {
        return packet instanceof ClientboundLevelParticlesPacket
                || packet instanceof ClientboundSoundPacket
                || packet instanceof ClientboundSoundEntityPacket
                || packet instanceof ClientboundStopSoundPacket
                || packet instanceof ClientboundLevelEventPacket
                || packet instanceof ClientboundBlockEventPacket
                || packet instanceof ClientboundBlockDestructionPacket;
    }

    public static void syncRecordsFromReplayServer(ReplayServer server) {
        LOGGED_MISSING_DIM_IDS.clear();
        replayDimIdRecord = null;

        Reflection api = reflection();
        if (api == null || server == null) {
            return;
        }
        try {
            Object serverRec = api.serverRecordField().get(null);
            if (serverRec == null) {
                BiMap<ResourceKey<Level>, Integer> biMap = HashBiMap.create();
                biMap.put(Level.OVERWORLD, 0);
                biMap.put(Level.NETHER, -1);
                biMap.put(Level.END, 1);
                List<ResourceKey<Level>> keys = new ArrayList<>(server.levelKeys());
                keys.sort(Comparator.comparing(k -> k.location().toString()));
                int nextId = 2;
                for (ResourceKey<Level> key : keys) {
                    if (!biMap.containsKey(key)) {
                        biMap.put(key, nextId++);
                    }
                }
                serverRec = api.dimIdRecordCtor().newInstance(biMap);
                api.serverRecordField().set(null, serverRec);
            }

            replayDimIdRecord = serverRec;
            api.clientRecordField().set(null, serverRec);

            Registry<DimensionType> dimTypeReg = server.registryAccess().registryOrThrow(Registries.DIMENSION_TYPE);
            CompoundTag typeTag = new CompoundTag();
            for (ServerLevel lvl : server.getAllLevels()) {
                ResourceLocation typeKey = dimTypeReg.getKey(lvl.dimensionType());
                if (typeKey != null) {
                    typeTag.putString(lvl.dimension().location().toString(), typeKey.toString());
                }
            }
            api.acceptTypeMapData().invoke(null, typeTag);
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to synchronize Immersive Portals dimension records for ReplayServer", t);
        }
    }

    public static void ensureDimensionRecords(ReplayServer server) {
        Reflection api = reflection();
        if (api == null || server == null) {
            return;
        }
        try {
            Object rec = replayDimIdRecord;
            if (rec == null) {
                rec = api.serverRecordField().get(null);
            }
            if (rec == null) {
                rec = api.clientRecordField().get(null);
            }
            if (rec == null) {
                syncRecordsFromReplayServer(server);
                return;
            }
            replayDimIdRecord = rec;
            if (api.clientRecordField().get(null) == null) {
                api.clientRecordField().set(null, rec);
            }
            if (api.serverRecordField().get(null) == null) {
                api.serverRecordField().set(null, rec);
            }
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to ensure Immersive Portals dimension records", t);
        }
    }

    @SuppressWarnings("unchecked")
    private static ResourceKey<Level> resolveDimKey(Reflection api, int dimIntId) {
        Object[] candidates = new Object[3];
        candidates[0] = replayDimIdRecord;
        try {
            candidates[1] = api.clientRecordField().get(null);
        } catch (Throwable ignored) {}
        try {
            candidates[2] = api.serverRecordField().get(null);
        } catch (Throwable ignored) {}

        for (Object rec : candidates) {
            if (rec == null) {
                continue;
            }
            try {
                ResourceKey<Level> dim = (ResourceKey<Level>) api.getDimFromIntOptional().invoke(rec, dimIntId);
                if (dim != null) {
                    return dim;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void applyDimSyncPayload(Reflection api, byte[] data) {
        if (api == null || data == null || data.length <= 1 || data[0] != 0) {
            return;
        }
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data, 1, data.length - 1));
        try {
            CompoundTag idMap = buf.readNbt();
            CompoundTag typeMap = buf.readNbt();
            if (idMap != null) {
                Object rec = api.tagToRecord().invoke(null, idMap);
                if (rec != null) {
                    replayDimIdRecord = rec;
                    api.clientRecordField().set(null, rec);
                    api.serverRecordField().set(null, rec);
                    LOGGED_MISSING_DIM_IDS.clear();
                }
            }
            if (typeMap != null) {
                api.acceptTypeMapData().invoke(null, typeMap);
            }
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to apply recorded Immersive Portals Dim_Sync packet", t);
        } finally {
            buf.release();
        }
    }

    @SuppressWarnings("unchecked")
    public static void appendDimSyncPacket(List<Packet<? super ClientGamePacketListener>> packets) {
        Reflection api = reflection();
        if (api == null) {
            return;
        }
        try {
            Object record = api.clientRecordField().get(null);
            if (record == null) {
                record = api.serverRecordField().get(null);
            }
            if (record == null) {
                return;
            }
            Predicate<ResourceKey<Level>> all = k -> true;
            CompoundTag idMap = (CompoundTag) api.recordToTag().invoke(null, record, all);

            CompoundTag typeMap = new CompoundTag();
            Map<ResourceKey<Level>, ResourceKey<DimensionType>> clientTypeMap =
                    (Map<ResourceKey<Level>, ResourceKey<DimensionType>>) api.clientTypeMapField().get(null);
            if (clientTypeMap != null) {
                for (Map.Entry<ResourceKey<Level>, ResourceKey<DimensionType>> entry : clientTypeMap.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        typeMap.putString(
                                entry.getKey().location().toString(),
                                entry.getValue().location().toString());
                    }
                }
            }

            FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            buf.writeByte(0); // Dim_Sync discriminator on iputil:messages
            buf.writeNbt(idMap);
            buf.writeNbt(typeMap);
            packets.add(new ClientboundCustomPayloadPacket(IPUTIL_MESSAGES, buf));
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to snapshot Immersive Portals Dim_Sync packet", t);
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean tryHandleRawGamePacket(
            ReplayServer server,
            ReplayGamePacketHandler handler,
            FriendlyByteBuf buf) {
        Reflection api = reflection();
        if (api == null) {
            return false;
        }

        ensureDimensionRecords(server);

        int startIdx = buf.readerIndex();
        int packetId;
        try {
            packetId = buf.readVarInt();
            int cpId = customPayloadPacketId;
            if (cpId < 0) {
                Packet<?> dummy = new ClientboundCustomPayloadPacket(
                        IPUTIL_MESSAGES, new FriendlyByteBuf(Unpooled.EMPTY_BUFFER));
                cpId = (int) api.getPacketId().invoke(null, dummy);
                customPayloadPacketId = cpId;
            }
            if (packetId != cpId) {
                buf.readerIndex(startIdx);
                return false;
            }
        } catch (Throwable t) {
            buf.readerIndex(startIdx);
            return false;
        }

        ResourceLocation channel;
        try {
            channel = buf.readResourceLocation();
        } catch (Throwable t) {
            buf.readerIndex(startIdx);
            return false;
        }

        if (!"imm_ptl".equals(channel.getNamespace()) || !"rd".equals(channel.getPath())) {
            buf.readerIndex(startIdx);
            return false;
        }

        if (buf.readableBytes() < 8) {
            Flashback.LOGGER.error("Truncated imm_ptl:rd packet ({} bytes remaining)", buf.readableBytes());
            buf.readerIndex(buf.writerIndex());
            return true;
        }

        int dimIntId = buf.readInt();
        int innerPacketId = buf.readInt();

        ResourceKey<Level> targetDim = resolveDimKey(api, dimIntId);
        if (targetDim == null) {
            if (LOGGED_MISSING_DIM_IDS.add(dimIntId)) {
                Flashback.LOGGER.error(
                        "Cannot decode imm_ptl:rd packet: missing dimension int ID {} (inner packet id {}). Known mappings:\n{}",
                        dimIntId, innerPacketId, replayDimIdRecord);
            }
            buf.readerIndex(buf.writerIndex());
            return true;
        }

        Packet<ClientGamePacketListener> inner;
        try {
            inner = (Packet<ClientGamePacketListener>) api.createPacketById().invoke(null, innerPacketId, buf);
        } catch (Throwable t) {
            Flashback.LOGGER.error(
                    "Failed to decode inner packet id {} inside imm_ptl:rd for dimension {}",
                    innerPacketId, targetDim.location(), t);
            buf.readerIndex(buf.writerIndex());
            return true;
        }

        if (buf.readerIndex() < buf.writerIndex()) {
            buf.readerIndex(buf.writerIndex());
        }

        if (inner == null) {
            Flashback.LOGGER.error(
                    "Unknown inner packet id {} inside imm_ptl:rd for dimension {}",
                    innerPacketId, targetDim.location());
            return true;
        }

        handler.flushPendingEntities();

        if (server.suppressTransientEffects && isTransientEffectPacket(inner)) {
            return true;
        }

        if (inner instanceof ClientboundLevelChunkWithLightPacket chunkPacket) {
            net.minecraft.server.level.ServerLevel targetLevel = server.getLevel(targetDim);
            if (targetLevel != null) {
                try {
                    int cx = chunkPacket.getX();
                    int cz = chunkPacket.getZ();
                    net.minecraft.world.level.chunk.LevelChunk srvChunk = targetLevel.getChunk(cx, cz);
                    var cData = chunkPacket.getChunkData();
                    srvChunk.replaceWithPacketData(
                            cData.getReadBuffer(),
                            cData.getHeightmaps(),
                            cData.getBlockEntitiesTagsConsumer(cx, cz));
                    applyLightDataToLevel(targetLevel, cx, cz, chunkPacket.getLightData());
                    srvChunk.setLightCorrect(true);
                    srvChunk.setUnsaved(true);
                    long chunkKey = new net.minecraft.world.level.ChunkPos(cx, cz).toLong();
                    ((com.moulberry.flashback.ext.ServerLevelExt) targetLevel)
                            .flashback$markChunkAsSendable(chunkKey);
                    for (ReplayPlayer viewer : server.getReplayViewers()) {
                        if (viewer.level() == targetLevel && viewer.trackingChunks.contains(chunkKey)) {
                            viewer.pendingChunks.add(chunkKey);
                        }
                    }
                } catch (Throwable t) {
                    Flashback.LOGGER.error("Failed applying imm_ptl:rd chunk to {}", targetDim.location(), t);
                }
            }
        }

        forwardRedirectedPacket(api, server, targetDim, inner);
        return true;
    }

    private static void forwardRedirectedPacket(
            Reflection api,
            ReplayServer server,
            ResourceKey<Level> targetDim,
            Packet<ClientGamePacketListener> inner) {
        try {
            if (inner instanceof net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket posPacket) {
                net.minecraft.server.level.ServerLevel targetLevel = server.getLevel(targetDim);
                if (targetLevel != null) {
                    if (!targetDim.equals(server.spawnLevel)) {
                        server.spawnLevel = targetDim;
                    }
                    for (ReplayPlayer viewer : server.getReplayViewers()) {
                        if (viewer.level() != targetLevel) {
                            viewer.teleportTo(
                                    targetLevel,
                                    posPacket.getX(), posPacket.getY(), posPacket.getZ(),
                                    java.util.Set.of(),
                                    posPacket.getYRot(), posPacket.getXRot()
                            );
                        }
                    }
                }
                return;
            }
            if (inner instanceof ClientboundCustomPayloadPacket cp) {
                FriendlyByteBuf src = cp.getData();
                byte[] copy = new byte[src != null ? src.readableBytes() : 0];
                if (src != null && copy.length > 0) {
                    src.getBytes(src.readerIndex(), copy);
                }
                if (src != null && src.refCnt() > 0) {
                    src.release();
                }
                inner = new ClientboundCustomPayloadPacket(
                        cp.getIdentifier(),
                        new FriendlyByteBuf(Unpooled.wrappedBuffer(copy))
                );
            }
            Packet<?> outbound = (Packet<?>) api.createRedirectedMessage().invoke(null, targetDim, inner);
            if (outbound != null) {
                if (server.isProcessingSnapshot || server.isSnapshotViewerPacketDeliveryPending()) {
                    server.deferSnapshotViewerPacket(outbound);
                } else {
                    for (ReplayPlayer viewer : server.getReplayViewers()) {
                        viewer.connection.send(outbound);
                    }
                }
            }
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to forward Immersive Portals redirected packet {} for {}",
                    inner.getClass().getName(), targetDim.location(), t);
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean handleReplayCustomPayload(
            ReplayServer server,
            ReplayGamePacketHandler handler,
            ClientboundCustomPayloadPacket packet) {
        ResourceLocation id = packet.getIdentifier();
        if (!isImmersivePortalsChannel(id)) {
            return false;
        }

        Reflection api = reflection();
        FriendlyByteBuf buf = packet.getData();

        if (api != null && "imm_ptl".equals(id.getNamespace()) && "rd".equals(id.getPath())) {
            try {
                ResourceKey<Level> targetDim = (ResourceKey<Level>) api.getRedirectedDimension().invoke(packet);
                Packet<ClientGamePacketListener> inner = (Packet<ClientGamePacketListener>) api.getRedirectedPacket().invoke(packet);
                if (targetDim == null || inner == null) {
                    return true;
                }
                if (server.suppressTransientEffects && isTransientEffectPacket(inner)) {
                    return true;
                }
                forwardRedirectedPacket(api, server, targetDim, inner);
            } catch (Throwable t) {
                Flashback.LOGGER.error("Failed to replay Immersive Portals redirected packet", t);
            } finally {
                if (buf != null && buf.refCnt() > 0) {
                    buf.release();
                }
            }
            return true;
        }

        byte[] data;
        try {
            data = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), data);
        } finally {
            if (buf != null && buf.refCnt() > 0) {
                buf.release();
            }
        }

        if (IPUTIL_MESSAGES.equals(id)) {
            applyDimSyncPayload(api, data);
        }

        if (IMM_PTL_CORE_MESSAGES.equals(id) && handleDimConfirmPayload(api, server, handler, data)) {
            return true;
        }

        if (server.isProcessingSnapshot || server.isSnapshotViewerPacketDeliveryPending()) {
            server.rememberSnapshotCustomPayload(id, data);
        } else {
            for (ReplayPlayer viewer : server.getReplayViewers()) {
                handler.sendCustomPayload(viewer, id, data);
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public static void appendSnapshotPackets(
            ClientLevel mainLevel,
            List<Packet<? super ClientGamePacketListener>> packets) {
        Reflection api = reflection();
        if (api == null || mainLevel == null) {
            return;
        }
        try {
            if (api.serverRecordField().get(null) == null) {
                Object clientRec = api.clientRecordField().get(null);
                if (clientRec != null) {
                    api.serverRecordField().set(null, clientRec);
                }
            }

            for (Entity entity : mainLevel.entitiesForRendering()) {
                if (api.portalClass().isInstance(entity)) {
                    Packet<ClientGamePacketListener> portalSpawn = entity.getAddEntityPacket();
                    if (portalSpawn != null) {
                        packets.add(portalSpawn);
                    }
                }
            }

            boolean initialized = (boolean) api.getIsInitialized().invoke(null);
            if (!initialized) {
                return;
            }
            Collection<ClientLevel> worlds = (Collection<ClientLevel>) api.getClientWorlds().invoke(null);
            if (worlds == null) {
                return;
            }
            ResourceKey<Level> mainDim = mainLevel.dimension();
            for (ClientLevel remoteLevel : worlds) {
                if (remoteLevel == null || remoteLevel == mainLevel || mainDim.equals(remoteLevel.dimension())) {
                    continue;
                }
                ResourceKey<Level> remoteDim = remoteLevel.dimension();
                ClientChunkCache chunkCache = remoteLevel.getChunkSource();
                for (LevelChunk chunk : getLoadedChunks(chunkCache)) {
                    ClientboundLevelChunkWithLightPacket chunkPacket =
                            new ClientboundLevelChunkWithLightPacket(chunk, remoteLevel.getLightEngine(), null, null);
                    Packet<? super ClientGamePacketListener> wrapped =
                            (Packet<? super ClientGamePacketListener>) api.createRedirectedMessage().invoke(null, remoteDim, chunkPacket);
                    if (wrapped != null) {
                        packets.add(wrapped);
                    }
                }
                for (Entity entity : remoteLevel.entitiesForRendering()) {
                    if (entity instanceof LocalPlayer || PacketHelper.shouldIgnoreEntity(entity)) {
                        continue;
                    }
                    Packet<? super ClientGamePacketListener> addPacket = api.portalClass().isInstance(entity)
                            ? entity.getAddEntityPacket()
                            : PacketHelper.createAddEntity(entity);
                    if (addPacket != null) {
                        Packet<? super ClientGamePacketListener> wrappedAdd =
                                (Packet<? super ClientGamePacketListener>) api.createRedirectedMessage().invoke(null, remoteDim, addPacket);
                        if (wrappedAdd != null) {
                            packets.add(wrappedAdd);
                        }
                    }
                    List<SynchedEntityData.DataValue<?>> nonDefault = entity.getEntityData().getNonDefaultValues();
                    if (nonDefault != null && !nonDefault.isEmpty()) {
                        ClientboundSetEntityDataPacket dataPacket = new ClientboundSetEntityDataPacket(entity.getId(), nonDefault);
                        Packet<? super ClientGamePacketListener> wrappedData =
                                (Packet<? super ClientGamePacketListener>) api.createRedirectedMessage().invoke(null, remoteDim, dataPacket);
                        if (wrappedData != null) {
                            packets.add(wrappedData);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed to snapshot Immersive Portals remote dimensions", t);
        }
    }

    private static volatile Class<?> immPtlChunkMapClass;
    private static volatile Method getCopiedChunkListMethod;
    private static volatile boolean immPtlChunkMapChecked;

    @SuppressWarnings("unchecked")
    public static List<LevelChunk> getLoadedChunks(ClientChunkCache chunkCache) {
        List<LevelChunk> result = new java.util.ArrayList<>();
        if (chunkCache == null) {
            return result;
        }
        if (isLoaded() && !immPtlChunkMapChecked) {
            try {
                ClassLoader loader = ImmersivePortalsCompat.class.getClassLoader();
                Class<?> cls = Class.forName("qouteall.imm_ptl.core.chunk_loading.ImmPtlClientChunkMap", false, loader);
                Method m = cls.getMethod("getCopiedChunkList");
                immPtlChunkMapClass = cls;
                getCopiedChunkListMethod = m;
            } catch (Throwable ignored) {
                immPtlChunkMapClass = null;
                getCopiedChunkListMethod = null;
            } finally {
                immPtlChunkMapChecked = true;
            }
        }
        Class<?> cls = immPtlChunkMapClass;
        Method m = getCopiedChunkListMethod;
        if (cls != null && m != null && cls.isInstance(chunkCache)) {
            try {
                List<LevelChunk> copied = (List<LevelChunk>) m.invoke(chunkCache);
                if (copied != null) {
                    for (LevelChunk c : copied) {
                        if (c != null) {
                            result.add(c);
                        }
                    }
                    return result;
                }
            } catch (Throwable t) {
                Flashback.LOGGER.error("Failed to read chunks from ImmPtlClientChunkMap", t);
            }
        }
        AtomicReferenceArray<LevelChunk> chunks = chunkCache.storage.chunks;
        for (int i = 0; i < chunks.length(); i++) {
            LevelChunk chunk = chunks.get(i);
            if (chunk != null) {
                result.add(chunk);
            }
        }
        return result;
    }

    private static volatile boolean dimChunkPosChecked;
    private static volatile Field dimChunkPosDimField;
    private static volatile Method dimChunkPosGetPosMethod;

    @SuppressWarnings("unchecked")
    public static boolean shouldSendTrackedChunk(ReplayServer server, Object dimChunkPos) {
        if (server == null || dimChunkPos == null) {
            return true;
        }
        try {
            if (!dimChunkPosChecked) {
                Class<?> cls = dimChunkPos.getClass();
                dimChunkPosDimField = cls.getField("dimension");
                dimChunkPosGetPosMethod = cls.getMethod("getChunkPos");
                dimChunkPosChecked = true;
            }
            if (dimChunkPosDimField == null || dimChunkPosGetPosMethod == null) {
                return true;
            }
            ResourceKey<Level> dim = (ResourceKey<Level>) dimChunkPosDimField.get(dimChunkPos);
            net.minecraft.world.level.ChunkPos pos =
                    (net.minecraft.world.level.ChunkPos) dimChunkPosGetPosMethod.invoke(dimChunkPos);
            if (dim == null || pos == null) {
                return true;
            }
            ServerLevel level = server.getLevel(dim);
            if (level == null) {
                return false;
            }
            boolean sendable = ((com.moulberry.flashback.ext.ServerLevelExt) level)
                    .flashback$shouldSendChunk(pos.toLong());
            return sendable;
        } catch (Throwable t) {
            return true;
        }
    }

    private static volatile Field trackerSeenByField = null;

    private static void sendRedirectedQuiet(
            Reflection api, ReplayPlayer viewer, ResourceKey<Level> targetDim, Packet<?> inner) {
        try {
            Packet<?> outbound = (Packet<?>) api.createRedirectedMessage().invoke(null, targetDim, inner);
            if (outbound != null) {
                viewer.connection.send(outbound);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void syncLocalPlayerForViewers(
            Reflection api,
            ReplayServer server,
            ServerLevel targetLevel,
            ResourceKey<Level> targetDim,
            int localPlayerId) {
        if (server == null || targetLevel == null || targetDim == null || localPlayerId == -1 || server.isProcessingSnapshot) {
            return;
        }

        Entity recEntity = targetLevel.getEntity(localPlayerId);
        if (!(recEntity instanceof net.minecraft.server.level.ServerPlayer sp) || sp instanceof ReplayPlayer) {
            return;
        }

        syncEntityTrackerForViewers(targetLevel, localPlayerId, server);
        Object tracker = null;
        try {
            if (chunkMapEntityMapField != null) {
                @SuppressWarnings("unchecked")
                it.unimi.dsi.fastutil.ints.Int2ObjectMap<?> entityMap =
                        (it.unimi.dsi.fastutil.ints.Int2ObjectMap<?>) chunkMapEntityMapField.get(
                                targetLevel.getChunkSource().chunkMap);
                if (entityMap != null) {
                    tracker = entityMap.get(localPlayerId);
                }
            }
            if (tracker != null && trackerSeenByField == null) {
                for (Field fld : tracker.getClass().getDeclaredFields()) {
                    if (java.util.Set.class.isAssignableFrom(fld.getType())) {
                        fld.setAccessible(true);
                        trackerSeenByField = fld;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        for (ReplayPlayer viewer : server.getReplayViewers()) {
            if (viewer.level() != targetLevel) {
                continue;
            }
            boolean seenBy = false;
            if (tracker != null && trackerSeenByField != null) {
                try {
                    Object setObj = trackerSeenByField.get(tracker);
                    if (setObj instanceof java.util.Set<?> s) {
                        seenBy = s.contains(viewer.connection);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!seenBy) {
                try {
                    viewer.connection.send(
                            net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket.createPlayerInitializing(
                                    java.util.List.of(sp)));
                    sendRedirectedQuiet(api, viewer, targetDim,
                            new net.minecraft.network.protocol.game.ClientboundAddPlayerPacket(sp));
                    sendRedirectedQuiet(api, viewer, targetDim,
                            new net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket(sp));
                    sendRedirectedQuiet(api, viewer, targetDim,
                            new net.minecraft.network.protocol.game.ClientboundRotateHeadPacket(
                                    sp, (byte) (sp.getYHeadRot() * 256.0F / 360.0F)));
                    List<SynchedEntityData.DataValue<?>> meta = sp.getEntityData().getNonDefaultValues();
                    if (meta != null && !meta.isEmpty()) {
                        sendRedirectedQuiet(api, viewer, targetDim,
                                new net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket(sp.getId(), meta));
                    }
                } catch (Throwable t) {
                    Flashback.LOGGER.error("Failed to sync recorded player packets for {}", targetDim.location(), t);
                }
            }
        }
    }

    private static boolean handleDimConfirmPayload(
            Reflection api,
            ReplayServer server,
            ReplayGamePacketHandler handler,
            byte[] data) {
        if (api == null || data == null || data.length < 29 || data[0] != 0) {
            return false;
        }
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
        try {
            buf.readByte(); // SimpleChannel discriminator 0 = Dim_Confirm
            int dimIntId = buf.readInt();
            double x = buf.readDouble();
            double y = buf.readDouble();
            double z = buf.readDouble();

            ensureDimensionRecords(server);
            ResourceKey<Level> targetDim = resolveDimKey(api, dimIntId);
            if (targetDim == null) {
                return false;
            }
            ServerLevel targetLevel = server.getLevel(targetDim);
            if (targetLevel == null) {
                return false;
            }

            boolean dimChanged = !targetDim.equals(server.spawnLevel);
            server.spawnLevel = targetDim;
            handler.setCurrentDimension(targetDim);

            boolean movedLocalPlayer = false;
            for (ServerLevel lvl : server.getAllLevels()) {
                Entity recPlayer = lvl.getEntity(handler.localPlayerId);
                if (recPlayer != null && !(recPlayer instanceof ReplayPlayer)) {
                    if (recPlayer.level() != targetLevel) {
                        recPlayer.teleportTo(targetLevel, x, y, z, java.util.Set.of(), recPlayer.getYRot(), recPlayer.getXRot());
                        movedLocalPlayer = true;
                    }
                    break;
                }
            }

            boolean movedViewer = false;
            for (ReplayPlayer viewer : server.getReplayViewers()) {
                if (server.isProcessingSnapshot) {
                    viewer.followLocalPlayerNextTick = true;
                } else if (viewer.level() != targetLevel) {
                    viewer.teleportTo(targetLevel, x, y, z, java.util.Set.of(), viewer.getYRot(), viewer.getXRot());
                    targetLevel.getChunkSource().move(viewer);
                    targetLevel.getChunkSource().move(viewer);
                    movedViewer = true;
                }
            }

            syncLocalPlayerForViewers(api, server, targetLevel, targetDim, handler.localPlayerId);
            return true;
        } catch (Throwable t) {
            Flashback.LOGGER.error("Failed handling Immersive Portals Dim_Confirm payload", t);
            return false;
        } finally {
            buf.release();
        }
    }

    private static void applyLightDataToLevel(
            ServerLevel level, int x, int z,
            net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData lightData) {
        if (lightData == null) {
            return;
        }
        net.minecraft.world.level.lighting.LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        lightEngine.retainData(new net.minecraft.world.level.ChunkPos(x, z), true);
        readSectionList(x, z, lightEngine, net.minecraft.world.level.LightLayer.SKY,
                lightData.getSkyYMask(), lightData.getEmptySkyYMask(), lightData.getSkyUpdates().iterator());
        readSectionList(x, z, lightEngine, net.minecraft.world.level.LightLayer.BLOCK,
                lightData.getBlockYMask(), lightData.getEmptyBlockYMask(), lightData.getBlockUpdates().iterator());
    }

    private static void readSectionList(
            int x, int z,
            net.minecraft.world.level.lighting.LevelLightEngine lightEngine,
            net.minecraft.world.level.LightLayer lightLayer,
            java.util.BitSet mask,
            java.util.BitSet emptyMask,
            java.util.Iterator<byte[]> updates) {
        for (int i = 0; i < lightEngine.getLightSectionCount(); ++i) {
            int sectionY = lightEngine.getMinLightSection() + i;
            boolean hasUpdate = mask.get(i);
            boolean isEmpty = emptyMask.get(i);
            if (hasUpdate || isEmpty) {
                lightEngine.queueSectionData(
                        lightLayer,
                        net.minecraft.core.SectionPos.of(x, sectionY, z),
                        hasUpdate
                                ? new net.minecraft.world.level.chunk.DataLayer(updates.next().clone())
                                : new net.minecraft.world.level.chunk.DataLayer()
                );
            }
        }
    }

    private static volatile boolean chunkMapEntityMapChecked;
    private static volatile Field chunkMapEntityMapField;
    private static volatile Method ieTrackerUpdateStatusMethod;
    private static volatile Method ieTrackerResendSpawnMethod;

    private static boolean syncEntityTrackerForViewers(ServerLevel targetLevel, int entityId, ReplayServer server) {
        if (targetLevel == null || entityId == -1 || server == null) {
            return false;
        }
        try {
            Object chunkMap = targetLevel.getChunkSource().chunkMap;
            if (!chunkMapEntityMapChecked) {
                for (Field f : chunkMap.getClass().getDeclaredFields()) {
                    if (it.unimi.dsi.fastutil.ints.Int2ObjectMap.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        chunkMapEntityMapField = f;
                        break;
                    }
                }
                chunkMapEntityMapChecked = true;
            }
            if (chunkMapEntityMapField == null) {
                return false;
            }
            @SuppressWarnings("unchecked")
            it.unimi.dsi.fastutil.ints.Int2ObjectMap<?> entityMap =
                    (it.unimi.dsi.fastutil.ints.Int2ObjectMap<?>) chunkMapEntityMapField.get(chunkMap);
            if (entityMap == null) {
                return false;
            }
            Object tracker = entityMap.get(entityId);
            if (tracker == null) {
                return false;
            }
            if (ieTrackerUpdateStatusMethod == null) {
                ieTrackerUpdateStatusMethod = tracker.getClass().getMethod(
                        "updateEntityTrackingStatus", net.minecraft.server.level.ServerPlayer.class);
                ieTrackerResendSpawnMethod = tracker.getClass().getMethod("resendSpawnPacketToTrackers");
            }
            boolean any = false;
            for (ReplayPlayer viewer : server.getReplayViewers()) {
                if (viewer.level() == targetLevel) {
                    ieTrackerUpdateStatusMethod.invoke(tracker, viewer);
                    any = true;
                }
            }
            if (any && ieTrackerResendSpawnMethod != null) {
                ieTrackerResendSpawnMethod.invoke(tracker);
            }
            return any;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Reflection reflection() {
        Reflection cached = reflection;
        if (cached != null || unavailable) {
            return cached;
        }
        synchronized (ImmersivePortalsCompat.class) {
            if (reflection != null || unavailable) {
                return reflection;
            }
            try {
                ClassLoader loader = ImmersivePortalsCompat.class.getClassLoader();
                Class<?> packetRedirection = Class.forName("qouteall.imm_ptl.core.network.PacketRedirection", false, loader);
                Class<?> customPayloadDuck = Class.forName("qouteall.imm_ptl.core.ducks.IECustomPayloadPacket", false, loader);
                Class<?> clientWorldLoader = Class.forName("qouteall.imm_ptl.core.ClientWorldLoader", false, loader);
                Class<?> portalClass = Class.forName("qouteall.imm_ptl.core.portal.Portal", false, loader);
                Class<?> dimIdRecordClass = Class.forName("qouteall.q_misc_util.dimension.DimensionIdRecord", false, loader);
                Class<?> dimTypeSyncClass = Class.forName("qouteall.q_misc_util.dimension.DimensionTypeSync", false, loader);

                Method createRedirectedMessage = packetRedirection.getMethod(
                        "createRedirectedMessage", ResourceKey.class, Packet.class);
                Method getPacketId = packetRedirection.getMethod("getPacketId", Packet.class);
                Method createPacketById = packetRedirection.getMethod("createPacketById", int.class, FriendlyByteBuf.class);
                Method getRedirectedDimension = customPayloadDuck.getMethod("ip_getRedirectedDimension");
                Method getRedirectedPacket = customPayloadDuck.getMethod("ip_getRedirectedPacket");
                Method getIsInitialized = clientWorldLoader.getMethod("getIsInitialized");
                Method getClientWorlds = clientWorldLoader.getMethod("getClientWorlds");

                Field clientRecordField = dimIdRecordClass.getField("clientRecord");
                Field serverRecordField = dimIdRecordClass.getField("serverRecord");
                Constructor<?> dimIdRecordCtor = dimIdRecordClass.getConstructor(BiMap.class);
                Method tagToRecord = dimIdRecordClass.getMethod("tagToRecord", CompoundTag.class);
                Method recordToTag = dimIdRecordClass.getMethod("recordToTag", dimIdRecordClass, Predicate.class);
                Method getDimFromIntOptional = dimIdRecordClass.getMethod("getDimFromIntOptional", int.class);

                Field clientTypeMapField = dimTypeSyncClass.getField("clientTypeMap");
                Method acceptTypeMapData = dimTypeSyncClass.getMethod("acceptTypeMapData", CompoundTag.class);

                reflection = new Reflection(
                        createRedirectedMessage,
                        getPacketId,
                        createPacketById,
                        getRedirectedDimension,
                        getRedirectedPacket,
                        getIsInitialized,
                        getClientWorlds,
                        portalClass,
                        clientRecordField,
                        serverRecordField,
                        dimIdRecordCtor,
                        tagToRecord,
                        recordToTag,
                        getDimFromIntOptional,
                        clientTypeMapField,
                        acceptTypeMapData
                );
            } catch (ClassNotFoundException e) {
                unavailable = true;
                if (LoaderCompat.isModLoaded("immersive_portals") || LoaderCompat.isModLoaded("imm_ptl_core")) {
                    Flashback.LOGGER.error("Immersive Portals is loaded but compat class was not found", e);
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                unavailable = true;
                Flashback.LOGGER.error("Immersive Portals compatibility could not initialize", e);
            }
            return reflection;
        }
    }

    private record Reflection(
            Method createRedirectedMessage,
            Method getPacketId,
            Method createPacketById,
            Method getRedirectedDimension,
            Method getRedirectedPacket,
            Method getIsInitialized,
            Method getClientWorlds,
            Class<?> portalClass,
            Field clientRecordField,
            Field serverRecordField,
            Constructor<?> dimIdRecordCtor,
            Method tagToRecord,
            Method recordToTag,
            Method getDimFromIntOptional,
            Field clientTypeMapField,
            Method acceptTypeMapData
    ) {}
}