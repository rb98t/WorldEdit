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

import com.sk89q.util.yaml.YAMLProcessor;

/**
 * Settings of the Folia edit engine, from the {@code folia.engine} section of {@code config.yml}.
 *
 * @param enabled whether commands run through the engine
 * @param maxBlocksPerTask changes applied per chunk task per tick
 * @param maxMillisPerTask time budget per chunk task per tick
 * @param maxChunksInFlight concurrent chunk tasks and snapshot requests per operation
 * @param maxCachedChunks chunk snapshots kept per operation
 */
public record FoliaEngineConfig(
    boolean enabled, int maxBlocksPerTask, int maxMillisPerTask, int maxChunksInFlight, int maxCachedChunks
) {

    /**
     * The defaults, used when the configuration has no {@code folia} section.
     */
    public static final FoliaEngineConfig DEFAULTS = new FoliaEngineConfig(true, 8192, 3, 16, 1024);

    /**
     * Read the settings.
     *
     * @param config the configuration
     * @return the settings
     */
    public static FoliaEngineConfig load(YAMLProcessor config) {
        return new FoliaEngineConfig(
            config.getBoolean("folia.engine.enabled", DEFAULTS.enabled()),
            Math.max(1, config.getInt("folia.engine.max-blocks-per-task", DEFAULTS.maxBlocksPerTask())),
            Math.max(1, config.getInt("folia.engine.max-millis-per-task", DEFAULTS.maxMillisPerTask())),
            Math.max(1, config.getInt("folia.engine.max-chunks-in-flight", DEFAULTS.maxChunksInFlight())),
            Math.max(16, config.getInt("folia.engine.max-cached-chunks", DEFAULTS.maxCachedChunks()))
        );
    }
}
