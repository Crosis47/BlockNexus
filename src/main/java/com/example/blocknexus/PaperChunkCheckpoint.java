package com.example.blocknexus;

import org.bukkit.World;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/**
 * Paper Moonrise bridge. Resolve the complete contract at enable, before admitting transfers.
 * Snapshot only the selected live holders, drain queued IO, then force their region files.
 * No chunk loads, save-all, world metadata serialization or changes to autosave settings.
 */
final class PaperChunkCheckpoint implements MinecraftSaves.Checkpoint {
    private final Method handle, scheduler, holder, current, entities, save, dirty, drain;
    private final Field manager;
    private final Object[] types;
    private final Method controller, cache, loaded, force;

    PaperChunkCheckpoint() {
        try {
            var craft = Class.forName("org.bukkit.craftbukkit.CraftWorld");
            handle = craft.getMethod("getHandle");
            var level = Class.forName("net.minecraft.server.level.ServerLevel");
            scheduler = level.getMethod("moonrise$getChunkTaskScheduler");
            manager = scheduler.getReturnType().getField("chunkHolderManager");
            holder = manager.getType().getMethod("getChunkHolder", int.class, int.class);
            var type = holder.getReturnType();
            current = type.getMethod("getCurrentChunk");
            entities = type.getMethod("getEntityChunk");
            save = type.getMethod("save", boolean.class);
            dirty = current.getReturnType().getMethod("isUnsaved");
            var io = Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO");
            var kind = Class.forName(io.getName() + "$RegionFileType");
            types = kind.getEnumConstants();
            if (types == null || types.length == 0) throw new IllegalStateException("Missing Paper region types");
            drain = io.getMethod("flush", level);
            controller = io.getMethod("getControllerFor", level, kind);
            cache = controller.getReturnType().getMethod("getCache");
            loaded = cache.getReturnType().getMethod("moonrise$getRegionFileIfLoaded", int.class, int.class);
            force = loaded.getReturnType().getMethod("flush");
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("Unsupported Paper chunk persistence API", failure);
        }
    }

    @Override public void persist(World world, Set<MinecraftSaves.Position> chunks) {
        try {
            Object level = handle.invoke(world);
            Object holders = manager.get(scheduler.invoke(level));
            var regions = new HashSet<MinecraftSaves.Position>();
            for (var pos : chunks) {
                Object target = holder.invoke(holders, pos.x(), pos.z());
                Object chunk = target == null ? null : current.invoke(target);
                if (chunk == null || entities.invoke(target) == null) {
                    throw new IllegalStateException("Transfer chunk unavailable " + pos);
                }
                save.invoke(target, false); // live autosave path, never the shutdown/unload path
                if ((boolean) dirty.invoke(chunk)) throw new IllegalStateException("Unsaved transfer chunk " + pos);
                regions.add(new MinecraftSaves.Position(pos.x() & ~31, pos.z() & ~31));
            }
            // This waits for queued work (including compression). It schedules no other saves.
            drain.invoke(null, level);
            for (Object type : types) {
                Object storage = cache.invoke(controller.invoke(null, level, type));
                for (var region : regions) {
                    // Use the same monitor as cache eviction. Empty data may have no region file.
                    synchronized (storage) {
                        Object file = loaded.invoke(storage, region.x(), region.z());
                        if (file != null) force.invoke(file);
                    }
                }
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("Paper transfer chunk checkpoint failed", failure);
        }
    }
}
