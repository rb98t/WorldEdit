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

package com.sk89q.worldedit.bukkit.folia;

import com.sk89q.worldedit.bukkit.BukkitWorld;
import com.sk89q.worldedit.bukkit.adapter.ChunkSnapshotAccess;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.math.BlockVector2;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.RegionOperationException;
import com.sk89q.worldedit.util.SideEffectSet;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockStateHolder;
import org.apache.logging.log4j.Logger;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.annotation.Nullable;

/**
 * One command running through the {@link FoliaEditEngine} on a worker thread.
 *
 * <p>World reads are served from chunk snapshots taken on the owning region; writes update the snapshot and are
 * queued per chunk, then applied on the owning region in small batches per tick. Only the worker thread waits;
 * region threads never block. All public methods run on the worker thread.</p>
 */
public final class FoliaEditOperation {

    private static final Logger LOGGER = LogManagerCompat.getLogger();
    private static final ThreadLocal<FoliaEditOperation> CURRENT = new ThreadLocal<>();
    private static final long WAIT_STEP_MILLIS = 500;
    private static final long WAIT_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private final FoliaEditEngine engine;
    private final FoliaEngineConfig config;
    private final Map<ChunkKey, ChunkWork> chunks = new LinkedHashMap<>(64, 0.75f, true);
    private final Semaphore snapshotSlots;
    private final Semaphore applySlots;
    private final AtomicInteger failedChanges = new AtomicInteger();
    private final AtomicBoolean loggedFailure = new AtomicBoolean();

    FoliaEditOperation(FoliaEditEngine engine, FoliaEngineConfig config) {
        this.engine = engine;
        this.config = config;
        this.snapshotSlots = new Semaphore(config.maxChunksInFlight());
        this.applySlots = new Semaphore(config.maxChunksInFlight());
    }

    /**
     * Get the operation bound to the current thread.
     *
     * @return the operation, or {@code null} outside the engine
     */
    @Nullable
    public static FoliaEditOperation current() {
        return CURRENT.get();
    }

    void bind() {
        CURRENT.set(this);
    }

    void unbind() {
        CURRENT.remove();
    }

    private record ChunkKey(UUID world, int x, int z) {
    }

    private static final class ChunkWork {
        private final BukkitWorld world;
        private final int x;
        private final int z;
        @Nullable
        private CompletableFuture<ChunkSnapshotAccess> snapshot;
        private final ConcurrentLinkedQueue<Consumer<BukkitWorld>> pending = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private volatile CompletableFuture<Void> drained = CompletableFuture.completedFuture(null);
        private int unsubmitted;

        private ChunkWork(BukkitWorld world, int x, int z) {
            this.world = world;
            this.x = x;
            this.z = z;
        }
    }

    // --- chunk bookkeeping ---------------------------------------------------------------------------------------

    private ChunkWork work(BukkitWorld world, int chunkX, int chunkZ) {
        ChunkKey key = new ChunkKey(world.getWorld().getUID(), chunkX, chunkZ);
        ChunkWork work = chunks.get(key);
        if (work == null) {
            evictIfNeeded();
            work = new ChunkWork(world, chunkX, chunkZ);
            chunks.put(key, work);
        }
        return work;
    }

    private void evictIfNeeded() {
        while (chunks.size() >= config.maxCachedChunks()) {
            Iterator<ChunkWork> iterator = chunks.values().iterator();
            ChunkWork eldest = iterator.next();
            // The eldest chunk's writes must be applied before its snapshot is dropped, so a later snapshot sees them
            submit(eldest);
            await(eldest.drained);
            if (eldest.snapshot != null) {
                awaitQuietly(eldest.snapshot);
            }
            iterator.remove();
        }
    }

    private ChunkSnapshotAccess snapshot(ChunkWork work) {
        if (work.snapshot == null) {
            requestSnapshot(work);
        }
        return await(Objects.requireNonNull(work.snapshot));
    }

    private void requestSnapshot(ChunkWork work) {
        acquire(snapshotSlots);
        CompletableFuture<ChunkSnapshotAccess> future = new CompletableFuture<>();
        work.snapshot = future;
        World world = work.world.getWorld();
        try {
            Bukkit.getRegionScheduler().execute(engine.plugin(), world, work.x, work.z, () -> {
                try {
                    future.complete(engine.adapter().snapshotChunk(world, work.x, work.z));
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                } finally {
                    snapshotSlots.release();
                }
            });
        } catch (Throwable t) {
            snapshotSlots.release();
            future.completeExceptionally(t);
        }
    }

    /**
     * Start fetching snapshots of the given chunks in the background, so later reads don't wait one by one.
     *
     * @param world the world
     * @param chunkPositions the chunks
     */
    public void prefetch(BukkitWorld world, Set<BlockVector2> chunkPositions) {
        checkRunning();
        if (chunkPositions.size() > config.maxCachedChunks() / 2) {
            return;
        }
        for (BlockVector2 chunk : chunkPositions) {
            ChunkWork work = work(world, chunk.x(), chunk.z());
            if (work.snapshot == null) {
                requestSnapshot(work);
            }
        }
    }

    // --- reads ---------------------------------------------------------------------------------------------------

    private ChunkSnapshotAccess snapshotAt(BukkitWorld world, BlockVector3 position) {
        return snapshot(work(world, position.x() >> 4, position.z() >> 4));
    }

    /**
     * Read a block.
     *
     * @param world the world
     * @param position the position
     * @return the block state
     */
    public BlockState getBlock(BukkitWorld world, BlockVector3 position) {
        checkRunning();
        return snapshotAt(world, position).getBlock(position.x(), position.y(), position.z());
    }

    /**
     * Read a block with its block entity data.
     *
     * @param world the world
     * @param position the position
     * @return the block
     */
    public BaseBlock getFullBlock(BukkitWorld world, BlockVector3 position) {
        checkRunning();
        return snapshotAt(world, position).getFullBlock(position.x(), position.y(), position.z());
    }

    /**
     * Read a biome.
     *
     * @param world the world
     * @param position the position
     * @return the biome
     */
    public BiomeType getBiome(BukkitWorld world, BlockVector3 position) {
        checkRunning();
        return snapshotAt(world, position).getBiome(position.x(), position.y(), position.z());
    }

    // --- writes --------------------------------------------------------------------------------------------------

    /**
     * Queue a block change.
     *
     * @param world the world
     * @param position the position
     * @param block the block
     * @param sideEffects the side effects to apply with it
     * @param <B> the block type
     * @return always true; failures are counted when the change is applied
     */
    public <B extends BlockStateHolder<B>> boolean setBlock(BukkitWorld world, BlockVector3 position, B block,
                                                            SideEffectSet sideEffects) {
        checkRunning();
        ChunkWork work = work(world, position.x() >> 4, position.z() >> 4);
        snapshot(work).setBlock(position.x(), position.y(), position.z(), block);
        enqueue(work, target -> target.setBlock(position, block, sideEffects));
        return true;
    }

    /**
     * Queue deferred side effects for a changed block; they run after the chunk's earlier changes.
     *
     * @param world the world
     * @param position the position
     * @param previousType the block before the change
     * @param sideEffects the side effects
     */
    public void applySideEffects(BukkitWorld world, BlockVector3 position, BlockState previousType,
                                 SideEffectSet sideEffects) {
        checkRunning();
        ChunkWork work = work(world, position.x() >> 4, position.z() >> 4);
        enqueue(work, target -> {
            var _ = target.applySideEffects(position, previousType, sideEffects);
        });
    }

    /**
     * Queue a biome change.
     *
     * @param world the world
     * @param position the position
     * @param biome the biome
     * @return always true
     */
    public boolean setBiome(BukkitWorld world, BlockVector3 position, BiomeType biome) {
        checkRunning();
        ChunkWork work = work(world, position.x() >> 4, position.z() >> 4);
        snapshot(work).setBiome(position.x(), position.y(), position.z(), biome);
        enqueue(work, target -> target.setBiome(position, biome));
        return true;
    }

    /**
     * Queue a task for each chunk, run on the chunk's region after the chunk's queued changes.
     *
     * @param world the world
     * @param chunkPositions the chunks
     * @param task the task
     */
    public void runForChunks(BukkitWorld world, Iterable<BlockVector2> chunkPositions, ChunkTask task) {
        checkRunning();
        List<ChunkWork> touched = new ArrayList<>();
        for (BlockVector2 chunk : chunkPositions) {
            ChunkWork work = work(world, chunk.x(), chunk.z());
            work.pending.add(target -> task.run(target, chunk));
            touched.add(work);
        }
        touched.forEach(this::submit);
    }

    /**
     * A task for one chunk.
     */
    @FunctionalInterface
    public interface ChunkTask {
        /**
         * Run the task.
         *
         * @param world the world
         * @param chunk the chunk
         */
        void run(BukkitWorld world, BlockVector2 chunk);
    }

    /**
     * Run code on the region owning a position and wait for it, after all queued changes are applied. Snapshots
     * around the position are dropped afterwards, as the code may change the world directly.
     *
     * @param world the world
     * @param position the position
     * @param task the task
     * @param <T> the result type
     * @return the result
     */
    public <T> T callOnOwner(BukkitWorld world, BlockVector3 position, Supplier<T> task) {
        checkRunning();
        flush();
        int chunkX = position.x() >> 4;
        int chunkZ = position.z() >> 4;
        CompletableFuture<T> result = new CompletableFuture<>();
        Bukkit.getRegionScheduler().execute(engine.plugin(), world.getWorld(), chunkX, chunkZ, () -> {
            try {
                result.complete(task.get());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        T value = await(result);
        chunks.keySet().removeIf(key -> Math.abs(key.x() - chunkX) <= 2 && Math.abs(key.z() - chunkZ) <= 2);
        return value;
    }

    private void enqueue(ChunkWork work, Consumer<BukkitWorld> change) {
        work.pending.add(change);
        if (++work.unsubmitted >= config.maxBlocksPerTask()) {
            submit(work);
        }
    }

    private void submit(ChunkWork work) {
        work.unsubmitted = 0;
        synchronized (work) {
            if (work.pending.isEmpty() || !work.scheduled.compareAndSet(false, true)) {
                // Nothing to do, or the running task picks up the new changes
                return;
            }
            acquire(applySlots);
            work.drained = new CompletableFuture<>();
        }
        schedule(work, false);
    }

    private void schedule(ChunkWork work, boolean nextTick) {
        World world = work.world.getWorld();
        try {
            if (nextTick) {
                var _ = Bukkit.getRegionScheduler().runDelayed(engine.plugin(), world, work.x, work.z,
                    _ -> apply(work), 1L);
            } else {
                Bukkit.getRegionScheduler().execute(engine.plugin(), world, work.x, work.z, () -> apply(work));
            }
        } catch (Throwable t) {
            finish(work, t);
        }
    }

    /**
     * Apply a batch of a chunk's changes. Runs on the region that owns the chunk.
     */
    private void apply(ChunkWork work) {
        if (!engine.isRunning()) {
            work.pending.clear();
            finish(work, stopped());
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.maxMillisPerTask());
        int applied = 0;
        Consumer<BukkitWorld> change;
        while ((change = work.pending.poll()) != null) {
            try {
                change.accept(work.world);
            } catch (Throwable t) {
                failedChanges.incrementAndGet();
                if (loggedFailure.compareAndSet(false, true)) {
                    LOGGER.warn("Failed to apply a change in chunk " + work.x + ", " + work.z
                        + " of world " + work.world.getName(), t);
                }
            }
            if (++applied >= config.maxBlocksPerTask() || System.nanoTime() > deadline) {
                break;
            }
        }
        synchronized (work) {
            if (!work.pending.isEmpty()) {
                schedule(work, true);
                return;
            }
            finishLocked(work, null);
        }
    }

    private void finish(ChunkWork work, @Nullable Throwable failure) {
        synchronized (work) {
            finishLocked(work, failure);
        }
    }

    private void finishLocked(ChunkWork work, @Nullable Throwable failure) {
        work.scheduled.set(false);
        applySlots.release();
        if (failure == null) {
            work.drained.complete(null);
        } else {
            work.drained.completeExceptionally(failure);
        }
    }

    /**
     * Submit every chunk's queued changes and wait until they are applied.
     */
    public void flush() {
        List<ChunkWork> works = new ArrayList<>(chunks.values());
        for (ChunkWork work : works) {
            submit(work);
        }
        for (ChunkWork work : works) {
            var _ = await(work.drained);
        }
    }

    /**
     * Get the number of changes that failed to apply.
     *
     * @return the number of failed changes
     */
    public int getFailedChanges() {
        return failedChanges.get();
    }

    // --- waiting (worker thread only) ----------------------------------------------------------------------------

    private void acquire(Semaphore semaphore) {
        long waited = 0;
        try {
            while (!semaphore.tryAcquire(WAIT_STEP_MILLIS, TimeUnit.MILLISECONDS)) {
                waited += WAIT_STEP_MILLIS;
                checkWaiting(waited);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(e);
        }
    }

    private <T> T await(CompletableFuture<T> future) {
        long waited = 0;
        while (true) {
            try {
                return future.get(WAIT_STEP_MILLIS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException _) {
                waited += WAIT_STEP_MILLIS;
                checkWaiting(waited);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException(e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw interrupted(e);
            }
        }
    }

    private void awaitQuietly(CompletableFuture<?> future) {
        try {
            var _ = await(future);
        } catch (RuntimeException _) {
            // Only waiting for completion here
        }
    }

    private void checkRunning() {
        if (!engine.isRunning()) {
            throw stopped();
        }
    }

    private RuntimeException interrupted(InterruptedException e) {
        if (!engine.isRunning()) {
            return stopped();
        }
        return new IllegalStateException("Interrupted while waiting for the region threads", e);
    }

    /**
     * The error for an operation stopped by the engine shutting down. It is a {@link RegionOperationException}
     * so that WorldEdit's command handling shows a message instead of logging an unexpected error.
     *
     * @return the exception to throw
     */
    static RuntimeException stopped() {
        return new RuntimeException(new RegionOperationException(
            TranslatableComponent.of("worldedit.bukkit.folia.engine-stopped")
        ));
    }

    private void checkWaiting(long waited) {
        checkRunning();
        if (waited >= WAIT_TIMEOUT_MILLIS) {
            throw new IllegalStateException("Timed out waiting for the region threads");
        }
    }
}
