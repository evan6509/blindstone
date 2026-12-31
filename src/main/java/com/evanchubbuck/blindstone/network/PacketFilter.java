package com.evanchubbuck.blindstone.network;

import com.evanchubbuck.blindstone.ChunkFilter;
import com.evanchubbuck.blindstone.ConcealmentPolicy;
import com.evanchubbuck.blindstone.SectionVisibility;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ClientboundPostEffectsPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundCustomReportDetailsPacket;
import net.minecraft.network.protocol.common.ClientboundServerLinksPacket;
import net.minecraft.network.protocol.common.ClientboundClearDialogPacket;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.common.ClientboundShowDialogPacket;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LevelEvent;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla 26.3 packet boundary. No input packet, shared chunk, or input light array is mutated.
 * Chunk and light publication requires a prepared coherent viewer-light provider. Unsupported
 * payload/entity schemas fail closed; no protected packet falls back to original world data.
 */
public final class PacketFilter {
    private PacketFilter() { }

    public interface Context {
        ServerLevel level();
        ConcealmentPolicy policy();
        boolean isAuthorized(BlockPos pos);
        /** Independent viewer knowledge. A currently public cell alone is insufficient. */
        default boolean discovered(BlockPos pos) {
            var mask = masks(ChunkPos.containing(pos)).get(pos.getY() >> 4);
            return mask != null && mask.isRevealed(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        }
        default boolean deferred() { return false; }
        /** Only a nearby prediction correction needs a hidden position on the wire. */
        default boolean needsCorrection(BlockPos pos) { return false; }
        default void observed(Packet<?> packet, boolean filtered) { }
        /** Must require both authorization and a spawn delivered to this viewer. */
        boolean isEntityVisible(int entityId);
        Map<Integer, SectionVisibility> masks(ChunkPos chunk);
        default Vec3 viewerPosition() { return Vec3.ZERO; }
        /** Must reject ids absent from the authoritative server level, even if supplied by a packet. */
        default boolean maySpawnEntity(int entityId) { return isEntityVisible(entityId); }
        default boolean isPlayerEntity(int entityId) { return false; }
        default boolean isEntityKnown(int entityId) { return isEntityVisible(entityId); }
        default void entitySpawned(int entityId) { }
        default boolean beforeFilter(Packet<?> packet) { return true; }
        default void entityRemoved(int entityId) { }
        /** Coherent viewer-filtered lighting must be prepared before chunk/light publication. */
        default ClientboundLightUpdatePacketData light(ChunkPos chunk) { throw new IllegalStateException("Filtered lighting is not ready"); }
    }

    /* Explicit 26.3 class identities. Unknown packets throw; they are never implicitly allowed. */
    private static final Set<Class<?>> PASSTHROUGH = Set.of(
            ClientboundBlockChangedAckPacket.class, ClientboundAwardStatsPacket.class,
            ClientboundChunksBiomesPacket.class, ClientboundChunkBatchFinishedPacket.class,
            ClientboundChunkBatchStartPacket.class, ClientboundChangeDifficultyPacket.class,
            ClientboundCommandSuggestionsPacket.class, ClientboundContainerClosePacket.class,
            ClientboundClearTitlesPacket.class, ClientboundContainerSetContentPacket.class,
            ClientboundContainerSetSlotPacket.class, ClientboundBossEventPacket.class,
            ClientboundCooldownPacket.class, ClientboundDeleteChatPacket.class,
            ClientboundDisguisedChatPacket.class, ClientboundCustomChatCompletionsPacket.class,
            ClientboundContainerSetDataPacket.class, ClientboundForgetLevelChunkPacket.class,
            ClientboundGameEventPacket.class, ClientboundCommandsPacket.class,
            ClientboundGameRuleValuesPacket.class, ClientboundInitializeBorderPacket.class,
            ClientboundLowDiskSpaceWarningPacket.class, ClientboundMerchantOffersPacket.class,
            ClientboundMapItemDataPacket.class, ClientboundOpenScreenPacket.class,
            ClientboundMoveVehiclePacket.class, ClientboundOpenBookPacket.class,
            ClientboundLoginPacket.class, ClientboundPlaceGhostRecipePacket.class,
            ClientboundPlayerAbilitiesPacket.class, ClientboundPlayerCombatEnterPacket.class,
            ClientboundPlayerInfoRemovePacket.class, ClientboundPlayerRotationPacket.class,
            ClientboundPlayerPositionPacket.class, ClientboundPlayerCombatEndPacket.class,
            ClientboundPlayerChatPacket.class, ClientboundPlayerInfoUpdatePacket.class,
            ClientboundRecipeBookAddPacket.class, ClientboundRespawnPacket.class,
            ClientboundSelectAdvancementsTabPacket.class, ClientboundRecipeBookSettingsPacket.class,
            ClientboundServerDataPacket.class, ClientboundRecipeBookRemovePacket.class,
            ClientboundSetActionBarTextPacket.class, ClientboundSetBorderLerpSizePacket.class,
            ClientboundSetBorderSizePacket.class, ClientboundSetBorderWarningDistancePacket.class,
            ClientboundSetBorderCenterPacket.class, ClientboundSetDisplayObjectivePacket.class,
            ClientboundResetScorePacket.class, ClientboundSetChunkCacheCenterPacket.class,
            ClientboundSetDefaultSpawnPositionPacket.class, ClientboundSetExperiencePacket.class,
            ClientboundSetPlayerInventoryPacket.class, ClientboundSetCursorItemPacket.class,
            ClientboundSetScorePacket.class, ClientboundSetSimulationDistancePacket.class,
            ClientboundSetHeldSlotPacket.class, ClientboundSetHealthPacket.class,
            ClientboundSetChunkCacheRadiusPacket.class, ClientboundSetSubtitleTextPacket.class,
            ClientboundSetTimePacket.class, ClientboundSetTitlesAnimationPacket.class,
            ClientboundSetPlayerTeamPacket.class, ClientboundSetObjectivePacket.class,
            ClientboundSystemChatPacket.class, ClientboundSetTitleTextPacket.class,
            ClientboundTabListPacket.class, ClientboundSetBorderWarningDelayPacket.class,
            ClientboundTickingStepPacket.class, ClientboundStopSoundPacket.class,
            ClientboundSoundPacket.class, ClientboundUpdateRecipesPacket.class,
            ClientboundStartConfigurationPacket.class, ClientboundUpdateAdvancementsPacket.class,
            ClientboundTickingStatePacket.class,
            net.minecraft.network.protocol.common.ClientboundKeepAlivePacket.class,
            net.minecraft.network.protocol.common.ClientboundPingPacket.class,
            net.minecraft.network.protocol.ping.ClientboundPongResponsePacket.class,
            net.minecraft.network.protocol.common.ClientboundDisconnectPacket.class,
            // Identifier-only player shader state, including the empty ordinary-placement state.
            ClientboundPostEffectsPacket.class,
            // Authored server UI/pack/endpoint metadata, like existing authored chat and item text.
            // Keep request/response semantics intact: in particular, never suppress a required pack.
            ClientboundResourcePackPushPacket.class, ClientboundResourcePackPopPacket.class,
            ClientboundCustomReportDetailsPacket.class, ClientboundServerLinksPacket.class,
            ClientboundClearDialogPacket.class, ClientboundTransferPacket.class,
            net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket.class);

    /** Returns a safe replacement, the unchanged safe packet, or null to suppress. */
    public static @Nullable Packet<?> filter(Packet<?> packet, Context context) {
        if (!context.level().getServer().isSameThread()) {
            throw new IllegalStateException("Outgoing filtering requires the owning server thread");
        }
        Packet<?> result = context.beforeFilter(packet) ? filterOwned(packet, context) : null;
        context.observed(packet, result != packet);
        return result;
    }

    private static @Nullable Packet<?> filterOwned(Packet<?> packet, Context context) {
        if (packet instanceof ClientboundBundlePacket bundle) {
            List<Packet<? super ClientGamePacketListener>> safe = new ArrayList<>();
            for (var child : bundle.subPackets()) addGamePacket(safe, filter(child, context));
            return safe.isEmpty() ? null : new ClientboundBundlePacket(safe);
        }
        if (packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            LevelChunk source = context.level().getChunkSource().getChunkNow(chunk.x(), chunk.z());
            if (source == null) throw new IllegalStateException("Cannot safely rebuild an unavailable chunk");
            return chunk(source, context);
        }
        if (packet instanceof ClientboundLightUpdatePacket light) {
            return new ClientboundLightUpdatePacket(light.x(), light.z(), context.light(new ChunkPos(light.x(), light.z())));
        }
        if (packet instanceof ClientboundBlockUpdatePacket update) {
            boolean visible = authorized(context, update.getPos());
            if (!visible && !context.needsCorrection(update.getPos())) return null;
            var state = visible ? currentUpdate(context, update.getPos(), update.getBlockState())
                    : context.policy().replacement(update.getPos().getY());
            return state == null ? null : new ClientboundBlockUpdatePacket(update.getPos().immutable(), state);
        }
        if (packet instanceof ClientboundSectionBlocksUpdatePacket update) return section(update, context);
        if (packet instanceof ClientboundBlockEntityDataPacket update) {
            var pos = update.getPos();
            if (!authorized(context, pos)) return null;
            if (!context.deferred()) return packet;
            var chunk = context.level().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            var entity = chunk == null ? null : chunk.getBlockEntities().get(pos);
            return entity == null ? null : entity.getUpdatePacket();
        }
        if (packet instanceof ClientboundBlockEventPacket event)
            return allowsBlockEffect(context, event.getPos(), event.getBlock().defaultBlockState()) ? packet : null;
        if (packet instanceof ClientboundAddTransientBlockPacket event)
            return allowsBlockEffect(context, event.getPos(), event.getBlockState()) ? packet : null;
        if (packet instanceof ClientboundBlockDestructionPacket event) {
            return authorized(context, event.getPos()) && context.isEntityVisible(event.getId()) ? packet : null;
        }
        if (packet instanceof ClientboundLevelEventPacket event) {
            return switch (event.getType()) {
                case LevelEvent.PARTICLES_AND_SOUND_DESTROY_BLOCK, LevelEvent.PARTICLES_DESTROY_BLOCK,
                        LevelEvent.PARTICLES_AND_SOUND_BRUSH_BLOCK_COMPLETE ->
                        allowsBlockEffect(context, event.getPos(), Block.stateById(event.getData())) ? packet : null;
                default -> authorized(context, event.getPos()) ? packet : null;
            };
        }
        if (packet instanceof ClientboundOpenSignEditorPacket sign) return authorized(context, sign.pos()) ? packet : null;
        if (packet instanceof ClientboundLevelParticlesPacket particles) {
            var pos = BlockPos.containing(particles.x(), particles.y(), particles.z());
            if (particles.particle() instanceof BlockParticleOption block && !allowsBlockEffect(context, pos, block.getState()))
                return null;
            return authorized(context, pos) && EntityPolicy.particle(particles.particle(), context) != null ? packet : null;
        }
        if (packet instanceof ClientboundExplodePacket explosion) return explosion(explosion, context);
        if (packet instanceof ClientboundSoundEntityPacket sound) {
            if (context.isEntityVisible(sound.getId())) return packet;
            Entity entity = context.level().getEntity(sound.getId());
            return entity == null ? null : new ClientboundSoundPacket(sound.getSound(), sound.getSource(),
                    entity.getX(), entity.getY(), entity.getZ(), sound.getVolume(), sound.getPitch(), sound.getSeed());
        }
        if (packet instanceof ClientboundAddEntityPacket spawn) return EntityPolicy.spawn(spawn, context);
        if (packet instanceof ClientboundSetEntityDataPacket metadata) return EntityPolicy.metadata(metadata, context);
        if (packet instanceof ClientboundRemoveEntitiesPacket removals) {
            var known = new IntArrayList();
            for (int id : removals.entityIds()) {
                if (context.isEntityKnown(id)) { known.add(id); context.entityRemoved(id); }
            }
            return known.isEmpty() ? null : new ClientboundRemoveEntitiesPacket(known);
        }
        if (packet instanceof ClientboundTeleportEntityPacket movement) {
            if (!context.isEntityVisible(movement.id())) return null;
            if (context.isPlayerEntity(movement.id())) return packet;
            Entity source = context.level().getEntity(movement.id());
            if (source == null || !authorized(context, source.blockPosition())) return null;
            // The server entity already has its accepted destination. Do not add a relative
            // change to that destination or rely on an unknown client's previous interpolation base.
            return new ClientboundTeleportEntityPacket(source.getId(), new PositionMoveRotation(source.position(),
                    source.getDeltaMovement(), source.getYRot(), source.getXRot()), Set.of(), movement.onGround());
        }
        if (packet instanceof ClientboundEntityPositionSyncPacket movement) {
            if (!context.isEntityVisible(movement.id())) return null;
            if (!context.isPlayerEntity(movement.id())) {
                if (!authorized(context, BlockPos.containing(movement.position().endPosition()))) return null;
                if (movement.position() instanceof PositionPath.Stepped path) {
                    for (var step : path.steps()) if (!authorized(context, BlockPos.containing(step.position()))) return null;
                }
            }
            return packet;
        }
        if (packet instanceof ClientboundMoveMinecartPacket movement) {
            if (!context.isEntityVisible(movement.entityId())) return null;
            for (var step : movement.lerpSteps()) if (!authorized(context, BlockPos.containing(step.position()))) return null;
            return packet;
        }
        if (packet instanceof ClientboundSetPassengersPacket passengers) {
            if (!context.isEntityVisible(passengers.getVehicle())) return null;
            var visible = new IntArrayList();
            for (int id : passengers.getPassengers()) if (context.isEntityVisible(id)) visible.add(id);
            if (visible.size() == passengers.getPassengers().length) return packet;
            var buffer = new FriendlyByteBuf(Unpooled.buffer());
            try {
                buffer.writeVarInt(passengers.getVehicle());
                buffer.writeVarIntArray(visible.toIntArray());
                return ClientboundSetPassengersPacket.STREAM_CODEC.decode(buffer);
            } finally { buffer.release(); }
        }
        if (packet instanceof ClientboundSetEntityLinkPacket link) {
            if (!context.isEntityVisible(link.getSourceId())) return null;
            if (link.getDestId() == 0 || context.isEntityVisible(link.getDestId())) return packet;
            Entity source = context.level().getEntity(link.getSourceId());
            return source == null ? null : new ClientboundSetEntityLinkPacket(source, null);
        }
        if (packet instanceof ClientboundTakeItemEntityPacket pickup) {
            return context.isEntityVisible(pickup.getItemId()) && context.isEntityVisible(pickup.getPlayerId()) ? packet : null;
        }
        if (packet instanceof ClientboundDamageEventPacket damage) {
            if (!context.isEntityVisible(damage.entityId())) return null;
            int cause = context.isEntityVisible(damage.sourceCauseId()) ? damage.sourceCauseId() : -1;
            int direct = context.isEntityVisible(damage.sourceDirectId()) ? damage.sourceDirectId() : -1;
            return new ClientboundDamageEventPacket(damage.entityId(), damage.sourceType(), cause, direct,
                    damage.sourcePosition().filter(pos -> authorized(context, BlockPos.containing(pos))));
        }
        int entityId = entityId(packet, context.level());
        if (entityId != Integer.MIN_VALUE) return context.isEntityVisible(entityId) ? packet : null;
        if (packet instanceof ClientboundCustomPayloadPacket custom) {
            var payload = custom.payload();
            // Vanilla brand and Fabric's bounded channel/version negotiation have no world fields.
            if (payload instanceof BrandPayload
                    || payload instanceof net.fabricmc.fabric.impl.networking.RegistrationPayload registration
                        && (registration.type().equals(net.fabricmc.fabric.impl.networking.RegistrationPayload.REGISTER)
                            || registration.type().equals(net.fabricmc.fabric.impl.networking.RegistrationPayload.UNREGISTER))
                    || payload instanceof net.fabricmc.fabric.impl.networking.CommonRegisterPayload
                    || payload instanceof net.fabricmc.fabric.impl.networking.CommonVersionPayload) return packet;
            throw new IllegalStateException("Unsupported custom gameplay payload");
        }
        // Cookie bytes and nested dialog action/template schemas have no audited world-data policy.
        // Disconnect explicitly; dropping these could leave a request/response workflow incoherent.
        if (packet instanceof ClientboundStoreCookiePacket || packet instanceof ClientboundShowDialogPacket
                || packet instanceof net.minecraft.network.protocol.cookie.ClientboundCookieRequestPacket) {
            throw new IllegalStateException("Unsupported protected-PLAY cookie/dialog schema: " + packet.getClass().getSimpleName());
        }
        // Debug, tag-query, waypoint, player-look-at, and custom payload paths intentionally fail closed.
        if (PASSTHROUGH.contains(packet.getClass())) return packet;
        if (packet instanceof ClientboundDebugBlockValuePacket || packet instanceof ClientboundDebugChunkValuePacket
                || packet instanceof ClientboundDebugEntityValuePacket || packet instanceof ClientboundDebugEventPacket
                || packet instanceof ClientboundDebugSamplePacket || packet instanceof ClientboundTagQueryPacket
                || packet instanceof ClientboundTrackedWaypointPacket || packet instanceof ClientboundPlayerLookAtPacket
                || packet instanceof ClientboundGameTestHighlightPosPacket || packet instanceof ClientboundTestInstanceBlockStatus
                ) return null;
        throw new IllegalStateException("Unaudited outgoing packet: " + packet.getClass().getName());
    }

    public static ClientboundLevelChunkWithLightPacket chunk(LevelChunk source, Context context) {
        return filterChunk(source, context);
    }

    public static ClientboundLevelChunkWithLightPacket filterChunk(LevelChunk source, Context context) {
        return new ClientboundLevelChunkWithLightPacket(source.getPos().x(), source.getPos().z(),
                ChunkFilter.snapshot(source, context.policy(), context.masks(source.getPos())), context.light(source.getPos()));
    }

    /** Independent masks for every vanilla light section, including the extra sections at both ends. */
    public static ClientboundLightUpdatePacketData darkLight(ServerLevel level) {
        int count = level.getLightEngine().getLightSectionCount();
        BitSet emptySky = new BitSet(count);
        emptySky.set(0, count);
        return new ClientboundLightUpdatePacketData(new BitSet(), new BitSet(), emptySky,
                (BitSet) emptySky.clone(), List.of(), List.of());
    }

    private static boolean authorized(Context context, BlockPos pos) {
        return !context.policy().protects(context.level(), pos) || context.isAuthorized(pos);
    }

    // A break effect can still name an ore after the block has become public air.
    // A delayed event can also predate a change to the terrain boundary. In either
    // case require independent discovery, even if the current coordinate is public.
    private static boolean allowsBlockEffect(Context context, BlockPos pos, BlockState historical) {
        var policy = context.policy();
        if (policy.protects(pos.getY()) && (policy.ores().hides(historical, pos.getY())
                || context.deferred() && policy.terrainEnabled())) return context.discovered(pos);
        return authorized(context, pos);
    }

    // Never pair today's public coordinate with yesterday's protected state.
    // Read only loaded chunks. Immediate non-ore corrections may be packet-specific.
    private static @Nullable BlockState currentUpdate(Context context,
            BlockPos pos, BlockState supplied) {
        if (!context.deferred() && !context.policy().ores().hides(supplied, pos.getY())) return supplied;
        var chunk = context.level().getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    private static Packet<?> section(ClientboundSectionBlocksUpdatePacket input, Context context) {
        var changes = new ShortOpenHashSet();
        var output = new LevelChunkSection(context.level().palettedContainerFactory());
        SectionPos[] section = new SectionPos[1];
        input.runUpdates((pos, state) -> {
            SectionPos current = SectionPos.of(pos);
            if (section[0] != null && !section[0].equals(current)) throw new IllegalStateException("Mixed section update");
            section[0] = current;
            boolean visible = authorized(context, pos);
            if (!visible && !context.needsCorrection(pos)) return;
            var safe = visible ? currentUpdate(context, pos, state) : context.policy().replacement(pos.getY());
            if (safe == null) return;
            changes.add(SectionPos.sectionRelativePos(pos));
            output.setBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15, safe);
        });
        return changes.isEmpty() ? null : new ClientboundSectionBlocksUpdatePacket(section[0], changes, output);
    }

    private static Packet<?> explosion(ClientboundExplodePacket source, Context context) {
        var center = BlockPos.containing(source.center());
        boolean visible = authorized(context, center);
        var centerParticle = visible ? EntityPolicy.particle(source.explosionParticle(), context) : null;
        if (centerParticle instanceof BlockParticleOption block && !allowsBlockEffect(context, center, block.getState()))
            centerParticle = null;
        boolean fullFootprint = visible && explosionFootprintAuthorized(source, context);
        var particles = WeightedList.<ExplosionParticleInfo>builder();
        if (fullFootprint) for (var weighted : source.blockParticles().unwrap()) {
            var option = EntityPolicy.particle(weighted.value().particle(), context);
            if (option != null && (!(option instanceof BlockParticleOption block)
                    || allowsBlockEffect(context, center, block.getState()))) particles.add(weighted.value(), weighted.weight());
        }
        var safe = new ClientboundExplodePacket(visible ? source.center() : context.viewerPosition(), visible ? source.radius() : 0,
                fullFootprint ? source.blockCount() : 0, source.playerKnockback(),
                centerParticle == null ? ParticleTypes.EXPLOSION : centerParticle, source.explosionSound(), particles.build(),
                visible && source.playSound());
        if (visible || !source.playSound()) return safe;
        var sound = new ClientboundSoundPacket(source.explosionSound(), SoundSource.BLOCKS,
                source.center().x(), source.center().y(), source.center().z(), 4.0F, 0.7F, 0);
        return new ClientboundBundlePacket(List.of(safe, sound));
    }

    private static boolean explosionFootprintAuthorized(ClientboundExplodePacket source, Context context) {
        double radius = source.radius();
        if (!Double.isFinite(radius) || radius < 0 || radius > 7) return false;
        // Each vanilla ray starts with <= 1.3 * radius, loses at least 0.225 per
        // 0.3-block step, and may sample a final cell near the end of that step.
        double reach = radius * 1.75 + 0.3;
        int minX = (int) Math.floor(source.center().x() - reach), maxX = (int) Math.floor(source.center().x() + reach);
        int minY = (int) Math.floor(source.center().y() - reach), maxY = (int) Math.floor(source.center().y() + reach);
        int minZ = (int) Math.floor(source.center().z() - reach), maxZ = (int) Math.floor(source.center().z() + reach);
        if ((long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1) > 4096) return false;
        var policy = context.policy();
        var pos = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            // A delayed count was computed before the blast changed the public boundary.
            boolean historical = context.deferred() && policy.protects(y) && (policy.terrainEnabled()
                    || y < policy.ores().maxBlockHeight() && !policy.ores().targets().isEmpty());
            for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
                pos.set(x, y, z);
                if (historical ? !context.discovered(pos) : !authorized(context, pos)) return false;
            }
        }
        return true;
    }

    private static int entityId(Packet<?> packet, ServerLevel level) {
        if (packet instanceof ClientboundPlayerCombatKillPacket p) return p.playerId();
        if (packet instanceof ClientboundAnimatePacket p) return p.getId();
        if (packet instanceof ClientboundHurtAnimationPacket p) return p.id();
        if (packet instanceof ClientboundProjectilePowerPacket p) return p.getId();
        if (packet instanceof ClientboundRemoveMobEffectPacket p) return p.entityId();
        if (packet instanceof ClientboundSetEquipmentPacket p) return p.getEntity();
        if (packet instanceof ClientboundSetEntityMotionPacket p) return p.id();
        if (packet instanceof ClientboundUpdateAttributesPacket p) return p.getEntityId();
        if (packet instanceof ClientboundUpdateMobEffectPacket p) return p.getEntityId();
        if (packet instanceof ClientboundTeleportEntityPacket p) return p.id();
        if (packet instanceof ClientboundMoveMinecartPacket p) return p.entityId();
        if (packet instanceof ClientboundEntityPositionSyncPacket p) return p.id();
        if (packet instanceof ClientboundMountScreenOpenPacket p) return p.getEntityId();
        if (packet instanceof ClientboundSwingAnimationPacket p) return p.entityId();
        Entity entity = null;
        if (packet instanceof ClientboundMoveEntityPacket p) entity = p.getEntity(level);
        else if (packet instanceof ClientboundEntityEventPacket p) entity = p.getEntity(level);
        else if (packet instanceof ClientboundRotateHeadPacket p) entity = p.getEntity(level);
        else if (packet instanceof ClientboundSetCameraPacket p) entity = p.getEntity(level);
        else return Integer.MIN_VALUE;
        return entity == null ? -1 : entity.getId();
    }

    @SuppressWarnings("unchecked")
    private static void addGamePacket(List<Packet<? super ClientGamePacketListener>> output, @Nullable Packet<?> packet) {
        if (packet == null) return;
        // No common/login packets are nested in a vanilla game bundle.
        if (packet instanceof ClientboundBundlePacket bundle) {
            for (var child : bundle.subPackets()) output.add(child);
        } else output.add((Packet<? super ClientGamePacketListener>) packet);
    }
}
