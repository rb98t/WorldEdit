/*
 * WorldEdit, a Minecraft world manipulation toolkit
 * Copyright (C) sk89q <http://www.sk89q.com>
 * Copyright (C) WorldEdit team and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.sk89q.worldedit.bukkit.adapter.impl.v26_4;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.Region;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StaticCache2D;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import javax.annotation.Nullable;

/**
 * Generates fresh chunks for a region without creating a temporary world.
 *
 * <p>The vanilla generation steps up to {@link ChunkStatus#FEATURES} are run on {@link ProtoChunk}s kept in a private
 * map, using the real level's generator, random state and structure settings. Nothing is registered with the level's
 * chunk system, so this works where temporary worlds can't be created (Folia). Light, spawning and the conversion to
 * full chunks are skipped; the caller copies blocks, block entities and biomes into the world through an extent.</p>
 */
final class PaperweightDetachedRegen {

    private static final List<ChunkStatus> STEPS = List.of(
        ChunkStatus.STRUCTURE_STARTS,
        ChunkStatus.STRUCTURE_REFERENCES,
        ChunkStatus.NOISE_BIOMES,
        ChunkStatus.BIOMES,
        ChunkStatus.TERRAIN,
        ChunkStatus.FEATURES
    );

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final WorldGenContext context;
    private final Map<ChunkPos, DetachedHolder> holders = new HashMap<>();

    PaperweightDetachedRegen(ServerLevel level) {
        this.level = level;
        this.generator = level.getChunkSource().getGenerator();
        this.context = new WorldGenContext(
            level,
            generator,
            level.getStructureTemplateManager(),
            level.getChunkSource().getLightEngine(),
            Runnable::run,
            _ -> {
            }
        );
    }

    /**
     * Generate every chunk the region touches up to {@link ChunkStatus#FEATURES}.
     *
     * @param region the region
     * @return the generated chunks, by position
     */
    Map<ChunkPos, ChunkAccess> generate(Region region) {
        BlockVector3 min = region.getMinimumPoint();
        BlockVector3 max = region.getMaximumPoint();
        int minChunkX = min.x() >> 4;
        int minChunkZ = min.z() >> 4;
        int maxChunkX = max.x() >> 4;
        int maxChunkZ = max.z() >> 4;

        ChunkStep featuresStep = ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES);
        // Features of a chunk also write into its neighbours (trees, ores, structure pieces), so the selection's
        // neighbours get features too; otherwise decorations rooted next to the selection would be missing in it
        int featureMargin = featuresStep.blockStateWriteRadius();
        for (ChunkStatus status : STEPS) {
            // Neighbours of the target chunks need earlier statuses, as far out as the vanilla pyramid requires
            int radius = featuresStep.getAccumulatedRadiusOf(status) + featureMargin;
            ChunkStep step = ChunkPyramid.GENERATION_PYRAMID.getStepTo(status);
            // Features write into neighbouring chunks, so they must run one chunk at a time. The other steps only
            // write their own chunk and run on the background executor (structure starts are submitted there
            // below, the generator does it itself for biomes and terrain), so starting all chunks first and waiting
            // afterwards generates them in parallel.
            boolean parallel = status != ChunkStatus.FEATURES;
            List<PendingStep> pending = new ArrayList<>();
            for (int chunkX = minChunkX - radius; chunkX <= maxChunkX + radius; chunkX++) {
                for (int chunkZ = minChunkZ - radius; chunkZ <= maxChunkZ + radius; chunkZ++) {
                    PendingStep started = startStep(step, chunkX, chunkZ);
                    if (started == null) {
                        continue;
                    }
                    if (parallel) {
                        pending.add(started);
                    } else {
                        started.complete();
                    }
                }
            }
            for (PendingStep started : pending) {
                started.complete();
            }
        }

        Map<ChunkPos, ChunkAccess> chunks = new HashMap<>();
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                ChunkPos pos = new ChunkPos(chunkX, chunkZ);
                chunks.put(pos, holder(chunkX, chunkZ).chunk);
            }
        }
        return chunks;
    }

    @Nullable
    private PendingStep startStep(ChunkStep step, int chunkX, int chunkZ) {
        DetachedHolder holder = holder(chunkX, chunkZ);
        if (holder.chunk.getPersistedStatus().isOrAfter(step.targetStatus())) {
            return null;
        }
        if (step.targetStatus() == ChunkStatus.STRUCTURE_STARTS) {
            // Same as the vanilla task, minus registering the starts with the real level's structure check. It must
            // not run on a tick thread: Paper fires the async-only AsyncStructureSpawnEvent while creating structures.
            ProtoChunk chunk = holder.chunk;
            CompletableFuture<ChunkAccess> future = CompletableFuture.completedFuture((Void) null).thenComposeAsync(_ -> {
                if (level.worldGenSettings.options().generateStructures()) {
                    return generator.createStructures(
                        level.registryAccess(),
                        level.getChunkSource().getGeneratorState(),
                        level.structureManager(),
                        chunk,
                        level.getStructureTemplateManager(),
                        level.dimension()
                    );
                }
                return CompletableFuture.<ChunkAccess>completedFuture(chunk);
            }, Util.backgroundExecutor()).thenApply(generated -> {
                if (generated instanceof ProtoChunk protoChunk) {
                    protoChunk.setPersistedStatus(ChunkStatus.STRUCTURE_STARTS);
                } else {
                    chunk.setPersistedStatus(ChunkStatus.STRUCTURE_STARTS);
                }
                return generated;
            });
            return new PendingStep(holder, future);
        }
        int radius = step.directDependencies().getRadius();
        StaticCache2D<GenerationChunkHolder> cache = StaticCache2D.create(chunkX, chunkZ, radius, this::holder);
        return new PendingStep(holder, step.apply(context, cache, holder.chunk));
    }

    private record PendingStep(DetachedHolder holder, CompletableFuture<ChunkAccess> result) {
        void complete() {
            ChunkAccess generated = result.join();
            if (generated instanceof ProtoChunk protoChunk && protoChunk != holder.chunk) {
                holder.chunk = protoChunk;
            }
        }
    }

    private DetachedHolder holder(int chunkX, int chunkZ) {
        return holders.computeIfAbsent(new ChunkPos(chunkX, chunkZ), pos -> new DetachedHolder(
            pos, new ProtoChunk(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null)
        ));
    }

    /**
     * A chunk holder that only hands out its private proto-chunk to {@link net.minecraft.server.level.WorldGenRegion}.
     */
    private static final class DetachedHolder extends GenerationChunkHolder {

        private ProtoChunk chunk;

        private DetachedHolder(ChunkPos pos, ProtoChunk chunk) {
            super(pos);
            this.chunk = chunk;
        }

        @Override
        protected void addSaveDependency(CompletableFuture<?> sync) {
        }

        @Override
        public int getTicketLevel() {
            return 0;
        }

        @Override
        public int getQueueLevel() {
            return 0;
        }

        @Override
        public @Nullable ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
            return chunk;
        }

        @Override
        public @Nullable ChunkAccess getChunkIfPresent(ChunkStatus status) {
            return chunk.getPersistedStatus().isOrAfter(status) ? chunk : null;
        }

        @Override
        public @Nullable ChunkAccess getLatestChunk() {
            return chunk;
        }

        @Override
        public @Nullable ChunkStatus getPersistedStatus() {
            return chunk.getPersistedStatus();
        }

        @Override
        public FullChunkStatus getFullStatus() {
            return FullChunkStatus.INACCESSIBLE;
        }
    }
}
