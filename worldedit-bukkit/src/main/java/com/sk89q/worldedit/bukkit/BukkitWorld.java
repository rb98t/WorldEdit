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

package com.sk89q.worldedit.bukkit;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.MaxChangedBlocksException;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.WorldEditException;
import com.sk89q.worldedit.blocks.BaseItem;
import com.sk89q.worldedit.blocks.BaseItemStack;
import com.sk89q.worldedit.bukkit.adapter.BukkitImplAdapter;
import com.sk89q.worldedit.bukkit.adapter.UnsupportedVersionEditException;
import com.sk89q.worldedit.bukkit.folia.FoliaEditOperation;
import com.sk89q.worldedit.bukkit.folia.FoliaRegionAccess;
import com.sk89q.worldedit.entity.BaseEntity;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.function.mask.Mask;
import com.sk89q.worldedit.internal.Constants;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.internal.wna.WorldNativeAccess;
import com.sk89q.worldedit.math.BlockVector2;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.regions.RegionOperationException;
import com.sk89q.worldedit.util.Direction;
import com.sk89q.worldedit.util.SideEffect;
import com.sk89q.worldedit.util.SideEffectSet;
import com.sk89q.worldedit.util.TreeGenerator;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import com.sk89q.worldedit.world.AbstractWorld;
import com.sk89q.worldedit.world.RegenOptions;
import com.sk89q.worldedit.world.biome.BiomeType;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockStateHolder;
import com.sk89q.worldedit.world.generation.ConfiguredFeatureType;
import com.sk89q.worldedit.world.generation.StructureType;
import com.sk89q.worldedit.world.generation.WorldEditTreeGeneration;
import com.sk89q.worldedit.world.weather.WeatherType;
import com.sk89q.worldedit.world.weather.WeatherTypes;
import io.papermc.lib.PaperLib;
import org.apache.logging.log4j.Logger;
import org.bukkit.Effect;
import org.bukkit.TreeType;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import javax.annotation.Nullable;

import static com.google.common.base.Preconditions.checkNotNull;

public class BukkitWorld extends AbstractWorld {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    private static final Map<Integer, Effect> effects = new HashMap<>();

    static {
        for (Effect effect : Effect.values()) {
            @SuppressWarnings("deprecation")
            int id = effect.getId();
            effects.put(id, effect);
        }
    }

    private final WeakReference<World> worldRef;
    private final WorldNativeAccess<?, ?, ?> worldNativeAccess;

    /**
     * Construct the object.
     *
     * @param world the world
     */
    public BukkitWorld(World world) {
        this.worldRef = new WeakReference<>(world);
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            this.worldNativeAccess = adapter.createWorldNativeAccess(world);
        } else {
            this.worldNativeAccess = null;
        }
    }

    @Override
    public List<com.sk89q.worldedit.entity.Entity> getEntities(Region region) {
        World world = getWorld();

        List<Entity> ents = world.getEntities();
        List<com.sk89q.worldedit.entity.Entity> entities = new ArrayList<>();
        for (Entity ent : ents) {
            if (region.contains(BukkitAdapter.asBlockVector(ent.getLocation()))) {
                entities.add(BukkitAdapter.adapt(ent));
            }
        }
        return entities;
    }

    @Override
    public List<com.sk89q.worldedit.entity.Entity> getEntities() {
        List<com.sk89q.worldedit.entity.Entity> list = new ArrayList<>();
        for (Entity entity : getWorld().getEntities()) {
            list.add(BukkitAdapter.adapt(entity));
        }
        return list;
    }

    @Nullable
    @Override
    public com.sk89q.worldedit.entity.Entity createEntity(com.sk89q.worldedit.util.Location location, BaseEntity entity) {
        if (WorldEditPlugin.getInstance().isFolia()) {
            throw new RuntimeException(new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.unsupported-on-folia")));
        }

        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            try {
                Entity createdEntity = adapter.createEntity(BukkitAdapter.adapt(getWorld(), location), entity);
                if (createdEntity != null) {
                    return new BukkitEntity(createdEntity);
                } else {
                    return null;
                }
            } catch (Exception e) {
                LOGGER.warn("Corrupt entity found when creating: " + entity.getType().id(), e);
                if (entity.getNbt() != null) {
                    LOGGER.warn(entity.getNbt().toString());
                }
                return null;
            }
        } else {
            return null;
        }
    }

    /**
     * Get the world handle.
     *
     * @return the world
     */
    public World getWorld() {
        return checkNotNull(worldRef.get(), "The world was unloaded and the reference is unavailable");
    }

    @Override
    public String getName() {
        return getWorld().getName();
    }

    @Override
    public String id() {
        return getWorld().getName().replace(" ", "_").toLowerCase(Locale.ROOT);
    }

    @Override
    public Path getStoragePath() {
        Path worldFolder = getWorld().getWorldFolder().toPath();
        return switch (getWorld().getEnvironment()) {
            case NETHER -> worldFolder.resolve("DIM-1");
            case THE_END -> worldFolder.resolve("DIM1");
            default -> worldFolder;
        };
    }

    @Override
    public int getBlockLightLevel(BlockVector3 pt) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, pt, () -> getBlockLightLevel(pt));
        }
        return getWorld().getBlockAt(pt.x(), pt.y(), pt.z()).getLightLevel();
    }

    @Override
    public boolean regenerate(Region region, Extent extent, RegenOptions options) {
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (WorldEditPlugin.getInstance().isFolia()) {
            // Folia can't create the temporary world used below, so generate the chunks detached from any world
            if (adapter == null) {
                throw new RuntimeException(new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.unsupported-on-folia")));
            }
            if (options.getSeed().isPresent()) {
                throw new RuntimeException(new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.folia.regen-seed-unsupported")));
            }
            if (FoliaEditOperation.current() == null && !FoliaRegionAccess.makeAccessible(getWorld(), region.getChunks())) {
                throw new RuntimeException(new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.folia.selection-not-accessible")));
            }
            try {
                return adapter.regenerateDetached(getWorld(), region, extent, options);
            } catch (UnsupportedOperationException e) {
                RegionOperationException unsupported = new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.unsupported-on-folia"));
                unsupported.initCause(e);
                throw new RuntimeException(unsupported);
            } catch (RuntimeException e) {
                if (Throwables.getCausalChain(e).stream().anyMatch(WorldEditException.class::isInstance)) {
                    // Already a user-facing error, e.g. from the Folia region guards
                    throw e;
                }
                LOGGER.warn("Regeneration on Folia failed.", e);
                RegionOperationException failed = new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.folia.regen-failed"));
                failed.initCause(e);
                throw new RuntimeException(failed);
            }
        }
        // The 26.1+ adapters regenerate using Paper-only internals
        if (!PaperLib.isPaper() && WorldEditPlugin.getInstance().getInternalPlatform().getDataVersion() >= Constants.DATA_VERSION_MC_26_1) {
            throw new RuntimeException(new RegionOperationException(TranslatableComponent.of("worldedit.bukkit.unsupported-on-non-paper")));
        }

        try {
            if (adapter != null) {
                return adapter.regenerate(getWorld(), region, extent, options);
            } else {
                throw new UnsupportedOperationException("Missing BukkitImplAdapter for this version.");
            }
        } catch (Exception e) {
            LOGGER.warn("Regeneration via adapter failed.", e);
            return false;
        }
    }

    @Override
    public boolean clearContainerBlockContents(BlockVector3 pt) {
        checkNotNull(pt);

        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            try {
                return adapter.clearContainerBlockContents(getWorld(), pt);
            } catch (Exception _) {
                // It's fine if we can't, we'll try the generic way below.
            }
        }

        if (!getBlock(pt).getBlockType().getMaterial().hasContainer()) {
            return false;
        }

        Block block = getWorld().getBlockAt(pt.x(), pt.y(), pt.z());
        BlockState state = PaperLib.isPaper() ? block.getState(false) : block.getState();
        if (!(state instanceof InventoryHolder inventoryHolder)) {
            return false;
        }

        Inventory inven = inventoryHolder.getInventory();
        if (inventoryHolder instanceof Chest chest) {
            inven = chest.getBlockInventory();
        }
        inven.clear();
        return true;
    }

    /**
     * An EnumMap that stores which WorldEdit TreeTypes apply to which Bukkit TreeTypes.
     * @deprecated because {@link com.sk89q.worldedit.util.TreeGenerator.TreeType} is
     */
    @Deprecated
    private static final EnumMap<TreeGenerator.TreeType, TreeType> treeTypeMapping =
            new EnumMap<>(TreeGenerator.TreeType.class);

    static {
        generateTreeMap();
    }

    @SuppressWarnings("deprecation")
    private static void generateTreeMap() {
        for (TreeGenerator.TreeType type : TreeGenerator.TreeType.values()) {
            try {
                TreeType bukkitType = TreeType.valueOf(type.name());
                treeTypeMapping.put(type, bukkitType);
            } catch (IllegalArgumentException _) {
                // Unhandled TreeType
            }
        }
        // Other mappings for WE-specific values
        treeTypeMapping.put(TreeGenerator.TreeType.SHORT_JUNGLE, TreeType.SMALL_JUNGLE);
        treeTypeMapping.put(TreeGenerator.TreeType.RANDOM, TreeType.BROWN_MUSHROOM);
        treeTypeMapping.put(TreeGenerator.TreeType.RANDOM_REDWOOD, TreeType.REDWOOD);
        treeTypeMapping.put(TreeGenerator.TreeType.PINE, TreeType.REDWOOD);
        treeTypeMapping.put(TreeGenerator.TreeType.RANDOM_BIRCH, TreeType.BIRCH);
        treeTypeMapping.put(TreeGenerator.TreeType.RANDOM_JUNGLE, TreeType.JUNGLE);
        treeTypeMapping.put(TreeGenerator.TreeType.RANDOM_MUSHROOM, TreeType.BROWN_MUSHROOM);
        for (TreeGenerator.TreeType type : TreeGenerator.TreeType.values()) {
            if (treeTypeMapping.get(type) == null) {
                WorldEdit.logger.error("No TreeType mapping for TreeGenerator.TreeType." + type);
            }
        }
    }

    @Deprecated
    public static TreeType toBukkitTreeType(TreeGenerator.TreeType type) {
        return treeTypeMapping.get(type);
    }

    @SuppressWarnings("deprecation")
    @Deprecated
    @Override
    public boolean generateTree(TreeGenerator.TreeType type, EditSession editSession, BlockVector3 pt) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            BlockVector3 position = pt;
            return foliaOperation.callOnOwner(this, position, () -> generateTree(type, editSession, position));
        }
        World world = getWorld();
        TreeType bukkitType = toBukkitTreeType(type);
        if (bukkitType == TreeType.CHORUS_PLANT) {
            pt = pt.add(0, 1, 0); // bukkit skips the feature gen which does this offset normally, so we have to add it back
        }
        return type != null && world.generateTree(
            BukkitAdapter.adapt(world, pt),
            ThreadLocalRandom.current(),
            bukkitType,
            block -> {
                Mask mask = editSession.getMask();
                var blockVector = BukkitAdapter.asBlockVector(block.getLocation());
                if (mask != null && !mask.test(blockVector)) {
                    return false;
                }
                try {
                    editSession.setBlock(blockVector, BukkitAdapter.adapt(block.getBlockData()));
                } catch (MaxChangedBlocksException _) {
                    // It's fine, we just stop generating.
                }
                return false;
            }
        );
    }

    @Override
    public boolean generateTree(com.sk89q.worldedit.world.generation.TreeType type, EditSession editSession, BlockVector3 position) throws MaxChangedBlocksException {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position, () -> {
                try {
                    return generateTree(type, editSession, position);
                } catch (MaxChangedBlocksException e) {
                    throw new RuntimeException(e);
                }
            });
        }
        Boolean customResult = WorldEditTreeGeneration.handleWorldEditTrees(this, type, editSession, position);
        if (customResult != null) {
            return customResult;
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.generateTree(type, getWorld(), editSession, position);
        }
        // No adapter, we can't generate this.
        return false;
    }

    @Override
    public void dropItem(Vector3 pt, BaseItemStack item) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            foliaOperation.callOnOwner(this, pt.toBlockPoint(), () -> {
                dropItem(pt, item);
                return null;
            });
            return;
        }
        World world = getWorld();
        world.dropItemNaturally(BukkitAdapter.adapt(world, pt), BukkitAdapter.adapt(item));
    }

    @Override
    public void checkLoadedChunk(BlockVector3 pt) {
        if (FoliaEditOperation.current() != null) {
            // The engine loads chunks on their own region when it takes a snapshot
            return;
        }
        World world = getWorld();

        world.getChunkAt(pt.x() >> 4, pt.z() >> 4);
    }

    @Override
    public boolean equals(Object other) {
        final World ref = worldRef.get();
        if (ref == null) {
            return false;
        }
        return switch (other) {
            case BukkitWorld bukkitWorld -> {
                World otherWorld = bukkitWorld.worldRef.get();
                yield ref.equals(otherWorld);
            }
            case com.sk89q.worldedit.world.World world -> world.getName().equals(ref.getName());
            case null, default -> false;
        };
    }

    @Override
    public int hashCode() {
        return getWorld().hashCode();
    }

    @Override
    public int getMaxY() {
        return getWorld().getMaxHeight() - 1;
    }

    @Override
    public int getMinY() {
        return getWorld().getMinHeight();
    }

    @Override
    public void fixAfterFastMode(Iterable<BlockVector2> chunks) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            foliaOperation.runForChunks(this, chunks, (world, chunk) -> world.fixAfterFastMode(List.of(chunk)));
            return;
        }
        World world = getWorld();
        for (BlockVector2 chunkPos : chunks) {
            world.refreshChunk(chunkPos.x(), chunkPos.z());
        }
    }

    @Override
    public void sendBiomeUpdates(Iterable<BlockVector2> chunks) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            foliaOperation.runForChunks(this, chunks, (world, chunk) -> world.sendBiomeUpdates(List.of(chunk)));
            return;
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            adapter.sendBiomeUpdates(getWorld(), chunks);
        }
    }

    @Deprecated
    @Override
    public boolean playEffect(Vector3 position, int type, int data) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position.toBlockPoint(), () -> playEffect(position, type, data));
        }
        World world = getWorld();

        final Effect effect = effects.get(type);
        if (effect == null) {
            return false;
        }

        world.playEffect(BukkitAdapter.adapt(world, position), effect, data);

        return true;
    }

    @Override
    public WeatherType getWeather() {
        if (getWorld().isThundering()) {
            return WeatherTypes.THUNDER_STORM;
        } else if (getWorld().hasStorm()) {
            return WeatherTypes.RAIN;
        }

        return WeatherTypes.CLEAR;
    }

    @Override
    public long getRemainingWeatherDuration() {
        return getWorld().getWeatherDuration();
    }

    @Override
    public void setWeather(WeatherType weatherType) {
        if (weatherType == WeatherTypes.THUNDER_STORM) {
            getWorld().setThundering(true);
        } else if (weatherType == WeatherTypes.RAIN) {
            getWorld().setStorm(true);
        } else {
            getWorld().setStorm(false);
            getWorld().setThundering(false);
        }
    }

    @Override
    public void setWeather(WeatherType weatherType, long duration) {
        // Who named these methods...
        if (weatherType == WeatherTypes.THUNDER_STORM) {
            getWorld().setThundering(true);
            getWorld().setThunderDuration((int) duration);
            getWorld().setWeatherDuration((int) duration);
        } else if (weatherType == WeatherTypes.RAIN) {
            getWorld().setStorm(true);
            getWorld().setWeatherDuration((int) duration);
        } else {
            getWorld().setStorm(false);
            getWorld().setThundering(false);
            getWorld().setWeatherDuration((int) duration);
        }
    }

    @Override
    public BlockVector3 getSpawnPosition() {
        return BukkitAdapter.asBlockVector(getWorld().getSpawnLocation());
    }

    @Override
    public void simulateBlockMine(BlockVector3 pt) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            foliaOperation.callOnOwner(this, pt, () -> {
                simulateBlockMine(pt);
                return null;
            });
            return;
        }
        getWorld().getBlockAt(pt.x(), pt.y(), pt.z()).breakNaturally();
    }

    @Override
    public boolean canPlaceAt(BlockVector3 position, com.sk89q.worldedit.world.block.BlockState blockState) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position, () -> canPlaceAt(position, blockState));
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.canPlaceAt(getWorld(), position, blockState);
        }
        // We can't check, so assume yes.
        return true;
    }

    @Override
    public boolean generateFeature(ConfiguredFeatureType type, EditSession editSession, BlockVector3 position) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position, () -> generateFeature(type, editSession, position));
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.generateFeature(type, getWorld(), editSession, position);
        }
        // No adapter, we can't generate this.
        return false;
    }

    @Override
    public boolean generateStructure(StructureType type, EditSession editSession, BlockVector3 position) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position, () -> generateStructure(type, editSession, position));
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.generateStructure(type, getWorld(), editSession, position);
        }
        // No adapter, we can't generate this.
        return false;
    }

    private static volatile boolean hasWarnedImplError = false;
    private static volatile boolean hasWarnedFoliaSideEffectError = false;

    private void checkFoliaRead(BlockVector3 position) {
        if (WorldEditPlugin.getInstance().isFolia()) {
            FoliaRegionAccess.checkRead(getWorld(), position);
        }
    }

    @Override
    public com.sk89q.worldedit.world.block.BlockState getBlock(BlockVector3 position) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.getBlock(this, position);
        }
        checkFoliaRead(position);
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            try {
                return adapter.getBlock(BukkitAdapter.adapt(getWorld(), position));
            } catch (Exception e) {
                if (!hasWarnedImplError) {
                    hasWarnedImplError = true;
                    LOGGER.warn("Unable to retrieve block via impl adapter", e);
                }
            }
        }
        if (WorldEditPlugin.getInstance().getLocalConfiguration().unsupportedVersionEditing) {
            Block bukkitBlock = getWorld().getBlockAt(position.x(), position.y(), position.z());
            return BukkitAdapter.adapt(bukkitBlock.getBlockData());
        } else {
            throw new RuntimeException(new UnsupportedVersionEditException());
        }
    }

    @Override
    public <B extends BlockStateHolder<B>> boolean setBlock(BlockVector3 position, B block, SideEffectSet sideEffects) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.setBlock(this, position, block, sideEffects);
        }
        boolean folia = WorldEditPlugin.getInstance().isFolia();
        if (folia) {
            sideEffects = FoliaRegionAccess.clipSideEffects(getWorld(), position, sideEffects);
        }
        clearContainerBlockContents(position);
        if (worldNativeAccess != null) {
            try {
                return worldNativeAccess.setBlock(position, block, sideEffects);
            } catch (Exception e) {
                if (folia && FoliaRegionAccess.isThreadCheckFailure(e)) {
                    throw FoliaRegionAccess.threadCheckFailed(position, e);
                }
                if (block instanceof BaseBlock baseBlock && baseBlock.getNbt() != null) {
                    LOGGER.warn("Tried to set a corrupt tile entity at " + position.toString()
                        + ": " + baseBlock.getNbt(), e);
                } else {
                    LOGGER.warn("Failed to set block via adapter, falling back to generic", e);
                }
            }
        }
        if (WorldEditPlugin.getInstance().getLocalConfiguration().unsupportedVersionEditing) {
            Block bukkitBlock = getWorld().getBlockAt(position.x(), position.y(), position.z());
            bukkitBlock.setBlockData(BukkitAdapter.adapt(block), sideEffects.doesApplyAny());
            return true;
        } else {
            throw new RuntimeException(new UnsupportedVersionEditException());
        }
    }

    @Override
    public BaseBlock getFullBlock(BlockVector3 position) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.getFullBlock(this, position);
        }
        checkFoliaRead(position);
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.getFullBlock(BukkitAdapter.adapt(getWorld(), position));
        } else {
            return getBlock(position).toBaseBlock();
        }
    }

    @Override
    public Set<SideEffect> applySideEffects(BlockVector3 position, com.sk89q.worldedit.world.block.BlockState previousType,
            SideEffectSet sideEffectSet) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null && worldNativeAccess != null) {
            foliaOperation.applySideEffects(this, position, previousType, sideEffectSet);
            return Sets.intersection(
                WorldEditPlugin.getInstance().getInternalPlatform().getSupportedSideEffects(),
                sideEffectSet.getSideEffectsToApply()
            );
        }
        if (worldNativeAccess != null) {
            if (WorldEditPlugin.getInstance().isFolia()) {
                sideEffectSet = FoliaRegionAccess.clipSideEffects(getWorld(), position, sideEffectSet);
                try {
                    worldNativeAccess.applySideEffects(position, previousType, sideEffectSet);
                } catch (IllegalStateException e) {
                    if (!FoliaRegionAccess.isThreadCheckFailure(e)) {
                        throw e;
                    }
                    // The block is already changed; skip the rest of its side effects instead of failing the edit
                    if (!hasWarnedFoliaSideEffectError) {
                        hasWarnedFoliaSideEffectError = true;
                        LOGGER.warn("Skipped side effects at " + position + " that reached another Folia region", e);
                    }
                    return ImmutableSet.of();
                }
            } else {
                worldNativeAccess.applySideEffects(position, previousType, sideEffectSet);
            }
            return Sets.intersection(
                    WorldEditPlugin.getInstance().getInternalPlatform().getSupportedSideEffects(),
                    sideEffectSet.getSideEffectsToApply()
            );
        }

        return ImmutableSet.of();
    }

    @Override
    public boolean useItem(BlockVector3 position, BaseItem item, Direction face) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.callOnOwner(this, position, () -> useItem(position, item, face));
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.simulateItemUse(getWorld(), position, item, face);
        }

        return false;
    }

    @Override
    public BiomeType getBiome(BlockVector3 position) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.getBiome(this, position);
        }
        checkFoliaRead(position);
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            return adapter.getBiome(BukkitAdapter.adapt(getWorld(), position));
        } else {
            return BukkitAdapter.adapt(getWorld().getBiome(position.x(), position.y(), position.z()));
        }
    }

    @Override
    public boolean setBiome(BlockVector3 position, BiomeType biome) {
        FoliaEditOperation foliaOperation = FoliaEditOperation.current();
        if (foliaOperation != null) {
            return foliaOperation.setBiome(this, position, biome);
        }
        BukkitImplAdapter adapter = WorldEditPlugin.getInstance().getBukkitImplAdapter();
        if (adapter != null) {
            adapter.setBiome(BukkitAdapter.adapt(getWorld(), position), biome);
        } else {
            getWorld().setBiome(position.x(), position.y(), position.z(), BukkitAdapter.adapt(biome));
        }
        return true;
    }

    @Override
    public boolean isValid() {
        return worldRef.get() != null;
    }
}
