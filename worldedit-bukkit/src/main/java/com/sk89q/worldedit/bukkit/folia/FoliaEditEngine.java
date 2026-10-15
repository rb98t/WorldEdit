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

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.sk89q.worldedit.bukkit.adapter.BukkitImplAdapter;
import com.sk89q.worldedit.extension.platform.Actor;
import com.sk89q.worldedit.internal.util.LogManagerCompat;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.util.formatting.text.TranslatableComponent;
import org.apache.logging.log4j.Logger;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Runs WorldEdit commands on Folia off the region threads.
 *
 * <p>Each command runs on a worker thread inside a {@link FoliaEditOperation}, which reads the world from chunk
 * snapshots and applies changes on the owning regions in small batches per tick. Commands of one actor run one after
 * another; commands of different actors run in parallel. See {@code docs/ai/folia-execution-engine.md}.</p>
 */
public final class FoliaEditEngine {

    private static final Logger LOGGER = LogManagerCompat.getLogger();

    private final Plugin plugin;
    private final Supplier<BukkitImplAdapter> adapter;
    private final Supplier<FoliaEngineConfig> config;
    private final ExecutorService workers = Executors.newCachedThreadPool(
        new ThreadFactoryBuilder().setNameFormat("WorldEdit Folia Worker #%d").setDaemon(true).build()
    );
    private final Map<Object, CompletableFuture<Void>> queues = new ConcurrentHashMap<>();
    private volatile boolean running = true;

    /**
     * Create the engine.
     *
     * @param plugin the plugin that owns scheduled tasks
     * @param adapter the current Bukkit adapter
     * @param config the current settings
     */
    public FoliaEditEngine(Plugin plugin, Supplier<BukkitImplAdapter> adapter,
                           Supplier<FoliaEngineConfig> config) {
        this.plugin = plugin;
        this.adapter = adapter;
        this.config = config;
    }

    Plugin plugin() {
        return plugin;
    }

    BukkitImplAdapter adapter() {
        BukkitImplAdapter current = adapter.get();
        if (current == null) {
            throw new IllegalStateException("No Bukkit adapter");
        }
        return current;
    }

    boolean isRunning() {
        return running;
    }

    /**
     * Check whether a command from this sender should run through the engine.
     *
     * @param sender the sender
     * @return true if the engine takes the command
     */
    public boolean accepts(CommandSender sender) {
        if (!running || !config.get().enabled()) {
            return false;
        }
        BukkitImplAdapter current = adapter.get();
        return current != null && current.supportsChunkSnapshots()
            && (sender instanceof Player || sender instanceof ConsoleCommandSender);
    }

    /**
     * Queue a command. It runs after the sender's previous commands, on a worker thread.
     *
     * @param sender the sender
     * @param actor the WorldEdit actor of the sender, for error messages
     * @param command the command
     */
    public void dispatch(CommandSender sender, Actor actor, Runnable command) {
        Object key = sender instanceof Player player ? player.getUniqueId() : sender.getName();
        queues.compute(key, (_, previous) -> {
            CompletableFuture<Void> before = previous == null ? CompletableFuture.completedFuture(null) : previous;
            CompletableFuture<Void> next = before.handle((_, _) -> null)
                .thenRunAsync(() -> run(actor, command), workers);
            var _ = next.whenComplete((_, _) -> queues.remove(key, next));
            return next;
        });
    }

    private void run(Actor actor, Runnable command) {
        if (!running) {
            return;
        }
        FoliaEditOperation operation = new FoliaEditOperation(this, config.get());
        operation.bind();
        try {
            command.run();
            operation.flush();
        } catch (Throwable t) {
            if (running) {
                LOGGER.warn("A WorldEdit command failed on the Folia edit engine", t);
            }
            actor.printError(TranslatableComponent.of(running
                ? "worldedit.bukkit.folia.engine-failed"
                : "worldedit.bukkit.folia.engine-stopped"));
        } finally {
            operation.unbind();
        }
        int failed = operation.getFailedChanges();
        if (failed > 0) {
            actor.printError(TranslatableComponent.of(
                "worldedit.bukkit.folia.engine-apply-failed", TextComponent.of(failed)
            ));
        }
    }

    /**
     * Stop accepting commands and fail the running ones. Changes that were not applied yet are lost.
     */
    public void shutdown() {
        running = false;
        workers.shutdownNow();
    }
}
