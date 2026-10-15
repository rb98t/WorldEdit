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

import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.bukkit.BukkitWorld;
import com.sk89q.worldedit.event.extent.EditSessionEvent;
import com.sk89q.worldedit.extension.platform.Actor;
import com.sk89q.worldedit.extent.AbstractDelegateExtent;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.function.operation.Operation;
import com.sk89q.worldedit.function.operation.RunContext;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.eventbus.Subscribe;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BlockStateHolder;
import org.apache.logging.log4j.Logger;
import org.bukkit.World;

import javax.annotation.Nullable;

public class FoliaExtentListener {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    @Subscribe
    public void onEditSessionCreation(EditSessionEvent event) {
        // This injects an extent that only allows modifying blocks & biomes that are within the current region.
        // This prevents WorldEdit from inadvertently causing chunk loads or other thread-shenanigans when running on Folia.
        // BEFORE_HISTORY keeps skipped changes out of the history, BEFORE_CHANGE also catches changes that bypass it;
        // BEFORE_REORDER would only repeat the BEFORE_HISTORY check.
        // Edits on the Folia edit engine can reach every chunk; it applies changes on the owning regions itself.
        if (event.getStage() == EditSession.Stage.BEFORE_REORDER
                || FoliaEditOperation.current() != null
                || !(event.getWorld() instanceof BukkitWorld bukkitWorld)) {
            return;
        }
        event.setExtent(new RegionGuardExtent(event.getExtent(), bukkitWorld.getWorld(), event.getActor()));
    }

    private static final class RegionGuardExtent extends AbstractDelegateExtent {

        private final World world;
        @Nullable
        private final Actor actor;
        private boolean hasLastChunk;
        private int lastChunkX;
        private int lastChunkZ;
        private boolean lastChunkOwned;
        private int skippedChanges;

        private RegionGuardExtent(Extent extent, World world, @Nullable Actor actor) {
            super(extent);
            this.world = world;
            this.actor = actor;
        }

        private boolean isWithinRegion(BlockVector3 location) {
            int chunkX = location.x() >> 4;
            int chunkZ = location.z() >> 4;
            // Ownership can't be lost while a region thread runs, and edits touch the same chunk many times in a row
            if (!hasLastChunk || chunkX != lastChunkX || chunkZ != lastChunkZ) {
                hasLastChunk = true;
                lastChunkX = chunkX;
                lastChunkZ = chunkZ;
                lastChunkOwned = FoliaRegionAccess.isOwned(world, chunkX, chunkZ);
            }
            if (!lastChunkOwned) {
                skippedChanges++;
            }
            return lastChunkOwned;
        }

        @Override
        public <T extends BlockStateHolder<T>> boolean setBlock(BlockVector3 location, T block) throws WorldEditException {
            if (isWithinRegion(location)) {
                return super.setBlock(location, block);
            }

            return false;
        }

        @Override
        public boolean setBiome(BlockVector3 position, BiomeType biome) {
            if (isWithinRegion(position)) {
                return super.setBiome(position, biome);
            }

            return false;
        }

        @Override
        protected Operation commitBefore() {
            // Run as an operation so that changes flushed by buffering extents above this one are counted as well
            return new Operation() {
                @Override
                public Operation resume(RunContext run) {
                    reportSkippedChanges();
                    return null;
                }

                @Override
                public void cancel() {
                }
            };
        }

        private void reportSkippedChanges() {
            if (skippedChanges == 0) {
                return;
            }
            int skipped = skippedChanges;
            skippedChanges = 0;
            if (actor != null) {
                actor.printError(TranslatableComponent.of(
                    "worldedit.bukkit.folia.skipped-outside-region", TextComponent.of(skipped)
                ));
            } else {
                LOGGER.warn("Skipped {} block/biome changes in world '{}' outside the current Folia region",
                    skipped, world.getName());
            }
        }
    }
}
