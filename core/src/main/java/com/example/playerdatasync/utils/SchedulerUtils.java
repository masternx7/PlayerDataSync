package com.example.playerdatasync.utils;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Paper/Folia-safe task helpers. Player-bound work uses the entity scheduler so
 * it follows the player across regions. Global/async work never falls back to
 * {@code Bukkit.getScheduler()} on Folia (that API throws).
 *
 * <p>On Spigot the Paper scheduler classes are absent; those code paths stay in
 * {@link PaperSchedulers} which is only loaded when the classes exist.
 */
public final class SchedulerUtils {
    private static final boolean IS_FOLIA;
    private static final boolean HAS_REGION_SCHEDULERS;
    private static final long PLAYER_CALL_TIMEOUT_SECONDS = 8L;

    static {
        boolean folia = false;
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            folia = true;
        } catch (ClassNotFoundException ignored) {
            // Not Folia
        }
        IS_FOLIA = folia;

        boolean regionSchedulers = false;
        try {
            Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler");
            regionSchedulers = true;
        } catch (ClassNotFoundException ignored) {
            // Spigot / older Paper
        }
        HAS_REGION_SCHEDULERS = regionSchedulers;
    }

    private SchedulerUtils() {
    }

    public static boolean isFolia() {
        return IS_FOLIA;
    }

    public static boolean hasRegionSchedulers() {
        return HAS_REGION_SCHEDULERS;
    }

    /**
     * True when this thread may legally read/write the given player right now.
     * On Folia that means the player's region thread; on Paper/Spigot the main thread.
     */
    public static boolean canAccessPlayerNow(Player player) {
        if (player == null) {
            return false;
        }
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.ownedByCurrentRegion(player);
        }
        return Bukkit.isPrimaryThread();
    }

    /**
     * True when blocking this thread to wait for another region would deadlock Folia.
     */
    public static boolean isTickThread() {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.isTickThread();
        }
        return Bukkit.isPrimaryThread();
    }

    public static CancellableTask runTask(Plugin plugin, Runnable task) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runGlobal(plugin, task);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTask(plugin, task));
    }

    /**
     * Run on the player's current region (EntityScheduler on Paper/Folia).
     * Follows the player if they move; skipped if the entity is retired.
     */
    public static CancellableTask runTask(Plugin plugin, Player player, Runnable task) {
        if (player == null) {
            return CancellableTask.none();
        }
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runOn(plugin, player, task, null);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTask(plugin, task));
    }

    public static CancellableTask runTask(Plugin plugin, Location location, Runnable task) {
        if (location == null || location.getWorld() == null) {
            return CancellableTask.none();
        }
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runAt(plugin, location, task);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTask(plugin, task));
    }

    public static CancellableTask runTaskAsync(Plugin plugin, Runnable task) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runAsync(plugin, task);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskAsynchronously(plugin, task));
    }

    public static CancellableTask runTaskLater(Plugin plugin, Runnable task, long delay) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runGlobalLater(plugin, task, delay);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskLater(plugin, task, delay));
    }

    public static CancellableTask runTaskLater(Plugin plugin, Player player, Runnable task, long delay) {
        if (player == null) {
            return CancellableTask.none();
        }
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runOnLater(plugin, player, task, null, delay);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskLater(plugin, task, delay));
    }

    public static CancellableTask runTaskLaterAsync(Plugin plugin, Runnable task, long delay) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runAsyncLater(plugin, task, delay);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, task, delay));
    }

    public static CancellableTask runTaskTimer(Plugin plugin, Runnable task, long delay, long period) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runGlobalTimer(plugin, task, delay, period);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskTimer(plugin, task, delay, period));
    }

    public static CancellableTask runTaskTimerAsync(Plugin plugin, Runnable task, long delay, long period) {
        if (HAS_REGION_SCHEDULERS) {
            return PaperSchedulers.runAsyncTimer(plugin, task, delay, period);
        }
        return CancellableTask.wrap(Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, task, delay, period));
    }

    /**
     * @deprecated Use {@link #isTickThread()} or {@link #canAccessPlayerNow(Player)}.
     * On Folia {@code Bukkit.isPrimaryThread()} is true for <em>any</em> region thread,
     * which is not enough to know whether a specific player is safe to touch.
     */
    @Deprecated
    public static boolean isPrimaryThread() {
        return isTickThread();
    }

    /**
     * Capture/apply player state on the thread that owns that player.
     *
     * <ul>
     *   <li>Already on the player's region (or main thread) → run immediately.</li>
     *   <li>Plugin disabling → run immediately (scheduled tasks may never run).</li>
     *   <li>Async caller → hop to the entity scheduler and wait.</li>
     *   <li>Another region/global tick thread → refuse to block (deadlock / dupe risk).</li>
     * </ul>
     */
    public static <T> T callOnPlayer(Plugin plugin, Player player, Callable<T> callable) throws Exception {
        if (player == null) {
            throw new IllegalArgumentException("player is null");
        }
        if (!plugin.isEnabled() || canAccessPlayerNow(player)) {
            return callable.call();
        }

        if (HAS_REGION_SCHEDULERS) {
            if (isTickThread()) {
                throw new IllegalStateException(
                        "Refusing to block a region/global thread while capturing "
                                + player.getName() + " on another region (deadlock / duplicate-data risk)");
            }
            CompletableFuture<T> future = new CompletableFuture<>();
            PaperSchedulers.runOn(plugin, player, () -> {
                try {
                    future.complete(callable.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            }, () -> future.completeExceptionally(new PlayerRetiredException(player.getName())));
            return getFuture(future, player.getName());
        }

        if (Bukkit.isPrimaryThread()) {
            return callable.call();
        }
        return Bukkit.getScheduler().callSyncMethod(plugin, callable).get(PLAYER_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * @deprecated Use {@link #callOnPlayer(Plugin, Player, Callable)} so the work
     * runs on the player's region instead of the global region.
     */
    @Deprecated
    public static <T> T callSyncMethod(Plugin plugin, Callable<T> callable) throws Exception {
        if (!plugin.isEnabled() || (!HAS_REGION_SCHEDULERS && Bukkit.isPrimaryThread())) {
            return callable.call();
        }
        if (HAS_REGION_SCHEDULERS) {
            if (isTickThread() && !plugin.isEnabled()) {
                return callable.call();
            }
            if (isTickThread()) {
                throw new IllegalStateException("Refusing to block a tick thread on GlobalRegionScheduler.call");
            }
            CompletableFuture<T> future = new CompletableFuture<>();
            PaperSchedulers.runGlobal(plugin, () -> {
                try {
                    future.complete(callable.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
            return getFuture(future, "global");
        }
        return Bukkit.getScheduler().callSyncMethod(plugin, callable).get(PLAYER_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Teleport without crossing regions unsafely. {@code after} always runs on the
     * player's entity thread (destination region after a successful Folia teleport).
     */
    public static void teleportPlayer(Plugin plugin, Player player, Location location, Consumer<Boolean> after) {
        if (player == null || location == null) {
            if (after != null) {
                after.accept(false);
            }
            return;
        }
        if (HAS_REGION_SCHEDULERS) {
            PaperSchedulers.teleportAsync(plugin, player, location, after);
            return;
        }
        runTask(plugin, player, () -> {
            boolean success = player.teleport(location);
            if (after != null) {
                after.accept(success);
            }
        });
    }

    public static void cancel(CancellableTask task) {
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
    }

    private static <T> T getFuture(CompletableFuture<T> future, String label) throws Exception {
        try {
            return future.get(PLAYER_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        } catch (TimeoutException e) {
            throw new TimeoutException("Timed out waiting for player thread: " + label);
        }
    }

    /**
     * Player was not on a region when the snapshot was requested (quit, or Folia
     * region handoff). Not a data-corruption error — callers should skip the save.
     */
    public static final class PlayerRetiredException extends Exception {
        public PlayerRetiredException(String playerName) {
            super("Player was not in a tickable region: " + playerName);
        }
    }

    /**
     * Handle for both BukkitTask and Folia ScheduledTask. Never cast Folia tasks
     * to BukkitTask (ClassCastException).
     */
    public interface CancellableTask {
        void cancel();

        boolean isCancelled();

        static CancellableTask none() {
            return NoneTask.INSTANCE;
        }

        static CancellableTask wrap(BukkitTask task) {
            if (task == null) {
                return none();
            }
            return new BukkitTaskHandle(task);
        }
    }

    private static final class NoneTask implements CancellableTask {
        private static final NoneTask INSTANCE = new NoneTask();

        @Override
        public void cancel() {
        }

        @Override
        public boolean isCancelled() {
            return true;
        }
    }

    private static final class BukkitTaskHandle implements CancellableTask {
        private final BukkitTask task;

        private BukkitTaskHandle(BukkitTask task) {
            this.task = task;
        }

        @Override
        public void cancel() {
            task.cancel();
        }

        @Override
        public boolean isCancelled() {
            return task.isCancelled();
        }
    }

    /**
     * Isolated so Spigot can load {@link SchedulerUtils} without Paper classes.
     * Only referenced when {@link #HAS_REGION_SCHEDULERS} is true.
     */
    private static final class PaperSchedulers {
        private PaperSchedulers() {
        }

        static boolean ownedByCurrentRegion(Entity entity) {
            try {
                return Bukkit.isOwnedByCurrentRegion(entity);
            } catch (Throwable t) {
                return Bukkit.isPrimaryThread();
            }
        }

        static boolean isTickThread() {
            // paper-api 1.21.1 has isOwnedByCurrentRegion but not isGlobalTickThread.
            // On Folia, isPrimaryThread() is already true for region and global tick threads.
            return Bukkit.isPrimaryThread();
        }

        static CancellableTask runGlobal(Plugin plugin, Runnable task) {
            Bukkit.getGlobalRegionScheduler().execute(plugin, task);
            return CancellableTask.none();
        }

        static CancellableTask runGlobalLater(Plugin plugin, Runnable task, long delayTicks) {
            return wrapScheduled(Bukkit.getGlobalRegionScheduler()
                    .runDelayed(plugin, scheduled -> task.run(), Math.max(1L, delayTicks)));
        }

        static CancellableTask runGlobalTimer(Plugin plugin, Runnable task, long delayTicks, long periodTicks) {
            return wrapScheduled(Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                    plugin, scheduled -> task.run(), Math.max(1L, delayTicks), Math.max(1L, periodTicks)));
        }

        static CancellableTask runAt(Plugin plugin, Location location, Runnable task) {
            Bukkit.getRegionScheduler().execute(plugin, location, task);
            return CancellableTask.none();
        }

        static CancellableTask runOn(Plugin plugin, Entity entity, Runnable task, Runnable retired) {
            return scheduleOnEntity(plugin, entity, task, retired, 0L);
        }

        static CancellableTask runOnLater(Plugin plugin, Entity entity, Runnable task, Runnable retired, long delayTicks) {
            return scheduleOnEntity(plugin, entity, task, retired, delayTicks);
        }

        /**
         * Do not gate on {@code Entity#isValid()} from an async thread — on Folia that
         * often returns false for online players and falsely trips the retired callback.
         * If the entity scheduler really retires an still-online player (region split),
         * fall back to the region scheduler at their current location so autosave/load
         * can finish instead of failing.
         */
        private static CancellableTask scheduleOnEntity(Plugin plugin, Entity entity, Runnable task,
                Runnable retired, long delayTicks) {
            if (entity == null) {
                if (retired != null) {
                    retired.run();
                }
                return CancellableTask.none();
            }
            if (entity instanceof Player player && !player.isOnline()) {
                if (retired != null) {
                    retired.run();
                }
                return CancellableTask.none();
            }

            Runnable retiredOrFallback = () -> {
                if (entity instanceof Player player && player.isOnline()) {
                    Location loc = player.getLocation();
                    if (loc != null && loc.getWorld() != null) {
                        if (delayTicks <= 0L) {
                            Bukkit.getRegionScheduler().execute(plugin, loc, task);
                        } else {
                            Bukkit.getRegionScheduler().runDelayed(plugin, loc, scheduled -> task.run(),
                                    Math.max(1L, delayTicks));
                        }
                        return;
                    }
                }
                if (retired != null) {
                    retired.run();
                }
            };

            io.papermc.paper.threadedregions.scheduler.ScheduledTask scheduled;
            if (delayTicks <= 0L) {
                scheduled = entity.getScheduler().run(plugin, t -> task.run(), retiredOrFallback);
            } else {
                scheduled = entity.getScheduler().runDelayed(plugin, t -> task.run(), retiredOrFallback,
                        Math.max(1L, delayTicks));
            }
            if (scheduled == null) {
                return CancellableTask.none();
            }
            return wrapScheduled(scheduled);
        }

        static CancellableTask runAsync(Plugin plugin, Runnable task) {
            return wrapScheduled(Bukkit.getAsyncScheduler().runNow(plugin, scheduled -> task.run()));
        }

        static CancellableTask runAsyncLater(Plugin plugin, Runnable task, long delayTicks) {
            long delayMs = Math.max(1L, delayTicks) * 50L;
            return wrapScheduled(Bukkit.getAsyncScheduler()
                    .runDelayed(plugin, scheduled -> task.run(), delayMs, TimeUnit.MILLISECONDS));
        }

        static CancellableTask runAsyncTimer(Plugin plugin, Runnable task, long delayTicks, long periodTicks) {
            long delayMs = Math.max(1L, delayTicks) * 50L;
            long periodMs = Math.max(1L, periodTicks) * 50L;
            return wrapScheduled(Bukkit.getAsyncScheduler()
                    .runAtFixedRate(plugin, scheduled -> task.run(), delayMs, periodMs, TimeUnit.MILLISECONDS));
        }

        static void teleportAsync(Plugin plugin, Player player, Location location, Consumer<Boolean> after) {
            player.teleportAsync(location).whenComplete((ok, err) -> {
                boolean success = err == null && Boolean.TRUE.equals(ok);
                runOn(plugin, player, () -> {
                    if (after != null) {
                        after.accept(success);
                    }
                }, () -> {
                    if (after != null) {
                        after.accept(false);
                    }
                });
            });
        }

        static CancellableTask wrapScheduled(io.papermc.paper.threadedregions.scheduler.ScheduledTask task) {
            if (task == null) {
                return CancellableTask.none();
            }
            return new CancellableTask() {
                @Override
                public void cancel() {
                    if (!task.isCancelled()) {
                        task.cancel();
                    }
                }

                @Override
                public boolean isCancelled() {
                    return task.isCancelled();
                }
            };
        }
    }
}
