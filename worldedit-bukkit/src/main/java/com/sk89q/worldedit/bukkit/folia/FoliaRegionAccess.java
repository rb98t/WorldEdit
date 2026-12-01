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

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.RegionOperationException;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import org.bukkit.Bukkit;
import org.bukkit.World;

/**
 * Helpers for checking which chunks the current Folia region thread may access.
 */
public final class FoliaRegionAccess {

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
}
