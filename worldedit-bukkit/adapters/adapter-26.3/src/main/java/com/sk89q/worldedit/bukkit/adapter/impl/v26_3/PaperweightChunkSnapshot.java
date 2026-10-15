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

package com.sk89q.worldedit.bukkit.adapter.impl.v26_3;

import com.sk89q.worldedit.bukkit.adapter.ChunkSnapshotAccess;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockStateHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.TagValueOutput;
import org.enginehub.linbus.tree.LinCompoundTag;

import java.util.HashMap;
import java.util.Map;

/**
 * A detached, mutable copy of a {@link LevelChunk}'s sections and block entities.
 */
final class PaperweightChunkSnapshot implements ChunkSnapshotAccess {

    private final PaperweightAdapter adapter;
    private final LevelChunkSection[] sections;
    private final int minSectionY;
    private final Map<Long, LinCompoundTag> blockEntities = new HashMap<>();
    private final Map<Long, BiomeType> biomeOverrides = new HashMap<>();

    /**
     * Copy the chunk. Must run on the thread that owns it.
     */
    PaperweightChunkSnapshot(PaperweightAdapter adapter, ServerLevel level, LevelChunk chunk) {
        this.adapter = adapter;
        this.minSectionY = level.getMinSectionY();
        LevelChunkSection[] source = chunk.getSections();
        this.sections = new LevelChunkSection[source.length];
        for (int i = 0; i < source.length; i++) {
            this.sections[i] = source[i].copy();
        }
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            BlockPos pos = blockEntity.getBlockPos();
            net.minecraft.nbt.CompoundTag tag = PaperweightLoggingProblemReporter.with(
                () -> "serializing block entity at " + pos,
                reporter -> {
                    var output = TagValueOutput.createWithContext(reporter, level.registryAccess());
                    blockEntity.saveWithId(output);
                    return output.buildResult();
                }
            );
            blockEntities.put(pos.asLong(), (LinCompoundTag) adapter.toNative(tag));
        }
    }

    private LevelChunkSection section(int y) {
        int index = (y >> 4) - minSectionY;
        if (index < 0 || index >= sections.length) {
            return null;
        }
        return sections[index];
    }

    @Override
    public BlockState getBlock(int x, int y, int z) {
        LevelChunkSection section = section(y);
        if (section == null) {
            return adapter.adapt(net.minecraft.world.level.block.Blocks.VOID_AIR.defaultBlockState());
        }
        return adapter.adapt(section.getBlockState(x & 15, y & 15, z & 15));
    }

    @Override
    public BaseBlock getFullBlock(int x, int y, int z) {
        BlockState state = getBlock(x, y, z);
        LinCompoundTag tag = blockEntities.get(BlockPos.asLong(x, y, z));
        return tag == null ? state.toBaseBlock() : state.toBaseBlock(tag);
    }

    @Override
    public BiomeType getBiome(int x, int y, int z) {
        BiomeType override = biomeOverrides.get(BlockPos.asLong(x >> 2, y >> 2, z >> 2));
        if (override != null) {
            return override;
        }
        LevelChunkSection section = section(y);
        if (section == null) {
            section = y < (minSectionY << 4) ? sections[0] : sections[sections.length - 1];
        }
        return adapter.adapt(section.getNoiseBiome(
            QuartPos.fromBlock(x) & 3, QuartPos.fromBlock(y) & 3, QuartPos.fromBlock(z) & 3
        ).value());
    }

    @Override
    public void setBlock(int x, int y, int z, BlockStateHolder<?> block) {
        LevelChunkSection section = section(y);
        if (section == null) {
            return;
        }
        section.setBlockState(x & 15, y & 15, z & 15, adapter.adapt(block.toImmutableState()), false);
        long key = BlockPos.asLong(x, y, z);
        LinCompoundTag tag = block instanceof BaseBlock baseBlock ? baseBlock.getNbt() : null;
        if (tag != null) {
            blockEntities.put(key, tag);
        } else {
            blockEntities.remove(key);
        }
    }

    @Override
    public void setBiome(int x, int y, int z, BiomeType biome) {
        biomeOverrides.put(BlockPos.asLong(x >> 2, y >> 2, z >> 2), biome);
    }
}
