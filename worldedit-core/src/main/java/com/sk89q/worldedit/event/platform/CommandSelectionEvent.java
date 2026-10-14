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

package com.sk89q.worldedit.event.platform;

import com.sk89q.worldedit.event.AbstractCancellable;
import com.sk89q.worldedit.extension.platform.Actor;
import com.sk89q.worldedit.regions.Region;
import com.sk89q.worldedit.util.formatting.text.Component;
import com.sk89q.worldedit.world.World;

import javax.annotation.Nullable;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Posted when a command resolves the actor's selection, before the command operates on it.
 *
 * <p>Listeners may cancel the event with a reason to stop the command before it touches the world,
 * for example when the platform cannot access part of the selection from the current thread.</p>
 */
public class CommandSelectionEvent extends AbstractCancellable {

    private final Actor actor;
    private final World world;
    private final Region selection;
    @Nullable
    private Component cancelReason;

    /**
     * Create a new instance.
     *
     * @param actor the actor running the command
     * @param world the world of the selection
     * @param selection the resolved selection
     */
    public CommandSelectionEvent(Actor actor, World world, Region selection) {
        this.actor = checkNotNull(actor);
        this.world = checkNotNull(world);
        this.selection = checkNotNull(selection);
    }

    /**
     * Get the actor running the command.
     *
     * @return the actor
     */
    public Actor getActor() {
        return actor;
    }

    /**
     * Get the world of the selection.
     *
     * @return the world
     */
    public World getWorld() {
        return world;
    }

    /**
     * Get the resolved selection.
     *
     * @return the selection
     */
    public Region getSelection() {
        return selection;
    }

    /**
     * Get the reason shown to the actor when the event was cancelled.
     *
     * @return the reason, or {@code null} if none was given
     */
    @Nullable
    public Component getCancelReason() {
        return cancelReason;
    }

    /**
     * Cancel the command, showing the given reason to the actor.
     *
     * @param reason the reason shown to the actor
     */
    public void cancel(Component reason) {
        this.cancelReason = checkNotNull(reason);
        setCancelled(true);
    }

}
