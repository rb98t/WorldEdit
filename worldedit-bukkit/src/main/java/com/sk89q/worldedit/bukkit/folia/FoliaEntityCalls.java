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

import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Runs code that touches an entity (usually a player) on the entity's own thread on Folia.
 */
public final class FoliaEntityCalls {

    private static final long CALL_TIMEOUT_SECONDS = 30;

    private FoliaEntityCalls() {
    }

    /**
     * Run a task on the entity's thread without waiting. Tasks for the same entity run in order. The task is
     * dropped if the entity is removed first.
     *
     * @param plugin the plugin
     * @param entity the entity
     * @param task the task
     */
    public static void run(Plugin plugin, Entity entity, Runnable task) {
        if (Bukkit.isOwnedByCurrentRegion(entity)) {
            task.run();
            return;
        }
        var _ = entity.getScheduler().execute(plugin, task, null, 1L);
    }

    /**
     * Run a task on the entity's thread and wait for its result. A tick thread that doesn't own the entity must not
     * wait for another region, so there the call is made directly.
     *
     * @param plugin the plugin
     * @param entity the entity
     * @param task the task
     * @param <T> the result type
     * @return the result
     */
    public static <T> T call(Plugin plugin, Entity entity, Supplier<T> task) {
        if (Bukkit.isOwnedByCurrentRegion(entity) || Bukkit.isPrimaryThread()) {
            return task.get();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        boolean scheduled = entity.getScheduler().execute(plugin, () -> {
            try {
                result.complete(task.get());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }, () -> result.completeExceptionally(new IllegalStateException("The entity is no longer available")), 1L);
        if (!scheduled) {
            throw new IllegalStateException("The entity is no longer available");
        }
        try {
            return result.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the entity's thread", e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("Timed out waiting for the entity's thread", e);
        }
    }
}
