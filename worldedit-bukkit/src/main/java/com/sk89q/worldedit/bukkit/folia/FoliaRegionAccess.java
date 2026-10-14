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

import com.sk89q.worldedit.math.BlockVector2;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.RegionOperationException;
import com.sk89q.worldedit.util.SideEffect;
import com.sk89q.worldedit.util.SideEffectSet;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * Helpers for checking which chunks the current Folia region thread may access.
 */
public final class FoliaRegionAccess {

    private static final BlockVector2[] NEIGHBOUR_OFFSETS = {
        BlockVector2.at(1, 0), BlockVector2.at(-1, 0), BlockVector2.at(0, 1), BlockVector2.at(0, -1),
    };

    /**
     * How far (in blocks) neighbour updates and shape updates of a changed block read and write around it.
     */
    private static final int SIDE_EFFECT_REACH = 2;

    private static final String THREAD_CHECK_FAILURE_PREFIX = "Thread failed main thread check";

    private FoliaRegionAccess() {
    }

    /**
     * Check whether the current thread owns the given chunk.
     *
     * @param world the world
     * @param chunkX the chunk X coordinate
     * @param chunkZ the chunk Z coordinate
     * @return true if the chunk may be accessed from the current thread
     */
    public static boolean isOwned(World world, int chunkX, int chunkZ) {
        return Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
    }

    /**
     * Throw a user-facing error if the current tick thread reads a block it doesn't own. Only call this on Folia.
     *
     * <p>Without this, Folia either throws an {@link IllegalStateException} when the chunk is unloaded, or the read
     * races with the region thread that owns the chunk. Threads that are not tick threads are left alone, as Folia
     * lets them load chunks by blocking.</p>
     *
     * @param world the world
     * @param position the position being read
     */
    public static void checkRead(World world, BlockVector3 position) {
        if (!Bukkit.isPrimaryThread()) {
            return;
        }
        if (!isOwned(world, position.x() >> 4, position.z() >> 4)) {
            throw new RuntimeException(new RegionOperationException(TranslatableComponent.of(
                "worldedit.bukkit.folia.read-outside-region",
                TextComponent.of(position.x() + ", " + position.y() + ", " + position.z())
            )));
        }
    }

    /**
     * Try to make every given chunk accessible from the current region thread.
     *
     * <p>Folia adds unloaded chunks next to a region to that region once a neighbouring chunk loads, so chunks
     * connected to the current region are loaded outwards from it until all of them are owned. Chunks that are
     * owned by another region, or not connected to the current one, can't be made accessible.</p>
     *
     * @param world the world
     * @param chunks the chunks that will be accessed
     * @return true if every chunk is now owned by the current region
     */
    public static boolean makeAccessible(World world, Set<BlockVector2> chunks) {
        Set<BlockVector2> remaining = new HashSet<>(chunks);
        Deque<BlockVector2> frontier = new ArrayDeque<>();
        while (!remaining.isEmpty()) {
            if (frontier.isEmpty()) {
                // (Re-)seed from every chunk that is owned now, including ones that joined the region meanwhile
                remaining.removeIf(chunk -> isOwned(world, chunk.x(), chunk.z()) && frontier.add(chunk));
                if (frontier.isEmpty()) {
                    break;
                }
            }
            BlockVector2 chunk = frontier.poll();
            boolean loaded = false;
            for (BlockVector2 offset : NEIGHBOUR_OFFSETS) {
                BlockVector2 neighbour = chunk.add(offset);
                if (!remaining.contains(neighbour)) {
                    continue;
                }
                if (!loaded && !isOwned(world, neighbour.x(), neighbour.z())) {
                    // Loading this (owned) chunk extends the region, which may bring the neighbour into it
                    var _ = world.getChunkAt(chunk.x(), chunk.z());
                    loaded = true;
                }
                if (isOwned(world, neighbour.x(), neighbour.z())) {
                    remaining.remove(neighbour);
                    frontier.add(neighbour);
                }
            }
        }

        return remaining.isEmpty();
    }

    /**
     * Turn off the side effects that read or update neighbouring blocks if they could reach a chunk that the
     * current region doesn't own.
     *
     * <p>Without this, neighbour notifications and shape updates of a block changed at the region border read the
     * neighbouring chunk, which makes Folia throw ("Cannot asynchronously load chunks"). The block itself is still
     * changed; only its neighbours are not updated.</p>
     *
     * @param world the world
     * @param position the changed block
     * @param sideEffects the requested side effects
     * @return the side effects that are safe to apply
     */
    public static SideEffectSet clipSideEffects(World world, BlockVector3 position, SideEffectSet sideEffects) {
        if (!sideEffects.shouldApply(SideEffect.NEIGHBORS)
                && !sideEffects.shouldApply(SideEffect.UPDATE)
                && !sideEffects.shouldApply(SideEffect.VALIDATION)) {
            return sideEffects;
        }
        int minChunkX = (position.x() - SIDE_EFFECT_REACH) >> 4;
        int maxChunkX = (position.x() + SIDE_EFFECT_REACH) >> 4;
        int minChunkZ = (position.z() - SIDE_EFFECT_REACH) >> 4;
        int maxChunkZ = (position.z() + SIDE_EFFECT_REACH) >> 4;
        if (minChunkX == maxChunkX && minChunkZ == maxChunkZ) {
            // Everything stays within the block's own chunk, which the edit already had to own
            return sideEffects;
        }
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                if (!isOwned(world, chunkX, chunkZ)) {
                    return sideEffects
                        .with(SideEffect.NEIGHBORS, SideEffect.State.OFF)
                        .with(SideEffect.UPDATE, SideEffect.State.OFF)
                        .with(SideEffect.VALIDATION, SideEffect.State.OFF);
                }
            }
        }
        return sideEffects;
    }

    /**
     * Check whether a throwable (or one of its causes) is a failed Folia thread-ownership check.
     *
     * @param throwable the throwable
     * @return true if Folia rejected an access from the current thread
     */
    public static boolean isThreadCheckFailure(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof IllegalStateException
                    && current.getMessage() != null
                    && current.getMessage().startsWith(THREAD_CHECK_FAILURE_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Create the user-facing error for a change that Folia rejected because it reached another region.
     *
     * @param position the position being changed
     * @param cause the failed thread check
     * @return the exception to throw
     */
    public static RuntimeException threadCheckFailed(BlockVector3 position, Throwable cause) {
        RegionOperationException exception = new RegionOperationException(TranslatableComponent.of(
            "worldedit.bukkit.folia.thread-check-failed",
            TextComponent.of(position.x() + ", " + position.y() + ", " + position.z())
        ));
        exception.initCause(cause);
        return new RuntimeException(exception);
    }
}
