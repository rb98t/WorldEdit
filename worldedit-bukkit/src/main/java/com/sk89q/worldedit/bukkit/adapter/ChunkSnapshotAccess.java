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

package com.sk89q.worldedit.bukkit.adapter;

import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockStateHolder;

/**
 * A mutable, detached copy of one chunk's blocks, block entities and biomes.
 *
 * <p>Created on the thread that owns the chunk, then used by a single other thread. Writes only change the copy.
 * Coordinates are world coordinates inside the chunk.</p>
 */
public interface ChunkSnapshotAccess {

    /**
     * Get the block at a position.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param z the z coordinate
     * @return the block state
     */
    BlockState getBlock(int x, int y, int z);

    /**
     * Get the block at a position, including its block entity data.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param z the z coordinate
     * @return the block
     */
    BaseBlock getFullBlock(int x, int y, int z);

    /**
     * Get the biome at a position.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param z the z coordinate
     * @return the biome
     */
    BiomeType getBiome(int x, int y, int z);

    /**
     * Set a block in the copy.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param z the z coordinate
     * @param block the block
     */
    void setBlock(int x, int y, int z, BlockStateHolder<?> block);

    /**
     * Set a biome in the copy.
     *
     * @param x the x coordinate
     * @param y the y coordinate
     * @param z the z coordinate
     * @param biome the biome
     */
    void setBiome(int x, int y, int z, BiomeType biome);
}
