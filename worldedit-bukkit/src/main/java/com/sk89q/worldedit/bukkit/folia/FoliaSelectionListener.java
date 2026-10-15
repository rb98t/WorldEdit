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
import com.sk89q.worldedit.event.platform.CommandSelectionEvent;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.util.eventbus.Subscribe;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;

/**
 * Refuses commands whose selection can't be accessed from the Folia region the command runs in,
 * before the command changes anything.
 */
public class FoliaSelectionListener {

    /**
     * Selections spanning more chunks than this are not pre-checked; reads and writes are still guarded per block.
     */
    private static final long MAX_CHECKED_CHUNKS = 1 << 16;

    @Subscribe
    public void onCommandSelection(CommandSelectionEvent event) {
        if (!(event.getWorld() instanceof BukkitWorld bukkitWorld)) {
            return;
        }
        Region selection = event.getSelection();
        FoliaEditOperation operation = FoliaEditOperation.current();
        if (operation != null) {
            // The edit engine can reach every chunk; just start loading the selection's snapshots in parallel
            operation.prefetch(bukkitWorld, selection.getChunks());
            return;
        }
        BlockVector3 min = selection.getMinimumPoint();
        BlockVector3 max = selection.getMaximumPoint();
        long chunkCount = ((long) (max.x() >> 4) - (min.x() >> 4) + 1) * ((long) (max.z() >> 4) - (min.z() >> 4) + 1);
        if (chunkCount > MAX_CHECKED_CHUNKS) {
            return;
        }
        if (!FoliaRegionAccess.makeAccessible(bukkitWorld.getWorld(), selection.getChunks())) {
            event.cancel(TranslatableComponent.of("worldedit.bukkit.folia.selection-not-accessible"));
        }
    }
}
