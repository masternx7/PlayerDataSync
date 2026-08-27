package com.example.playerdatasync.listeners;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerExpChangeEvent;
import org.bukkit.event.player.PlayerLevelChangeEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.enchantment.EnchantItemEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.example.playerdatasync.core.PlayerDataSync;
import com.example.playerdatasync.database.DatabaseManager;
import com.example.playerdatasync.managers.MessageManager;
import com.example.playerdatasync.utils.SchedulerUtils;

public class PlayerDataListener implements Listener {
    private final PlayerDataSync plugin;
    private final DatabaseManager dbManager;
    private final MessageManager messageManager;
    private final Map<UUID, Long> lastXpSaveTime = new ConcurrentHashMap<UUID, Long>();
    private static final long XP_SAVE_DEBOUNCE_MS = 250L;

    public PlayerDataListener(PlayerDataSync plugin, DatabaseManager dbManager) {
        this.plugin = plugin;
        this.dbManager = dbManager;
        this.messageManager = plugin.getMessageManager();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (plugin.isMaintenanceMode()) {
            event.getPlayer().sendMessage("§c§l[!] §cMaintenance Mode is active. Your data will not be loaded.");
            return;
        }
        Player player = event.getPlayer();

        // Mark loading immediately (before the async task) so that autosave and other
        // background saves do not write a default/spawn-state snapshot to the DB while
        // we are still fetching the real data.  This prevents the join race condition
        // where autosave captures an empty inventory, writes it to the DB, and the
        // subsequent loadPlayer query then reads back that empty (wrong) record.
        // Epoch is bumped so a previous session's delayed apply cannot land on this join.
        final int loadEpoch = plugin.beginPlayerLoad(player.getUniqueId());

        if (plugin.getConfigManager() != null && plugin.getConfigManager().shouldShowSyncMessages()
            && player.hasPermission("playerdatasync.message.show.loading")) {
            player.sendMessage(messageManager.get("prefix") + " " + messageManager.get("loading"));
        }

        SchedulerUtils.runTaskLaterAsync(plugin, () -> {
            try {
                long start = System.currentTimeMillis();
                dbManager.loadPlayer(player);
                plugin.getProfileManager().record("PlayerJoin-Load", System.currentTimeMillis() - start);

                if (player.isOnline() && plugin.isCurrentLoadEpoch(player.getUniqueId(), loadEpoch)
                    && plugin.getConfigManager() != null
                    && plugin.getConfigManager().shouldShowSyncMessages()
                    && player.hasPermission("playerdatasync.message.show.loaded")) {
                    SchedulerUtils.runTask(plugin, player, () ->
                        player.sendMessage(messageManager.get("prefix") + " " + messageManager.get("loaded")));
                }
            } catch (Exception e) {
                plugin.getLogger().severe("Error loading data for " + player.getName() + ": " + e.getMessage());
                if (player.isOnline() && plugin.isCurrentLoadEpoch(player.getUniqueId(), loadEpoch)
                    && plugin.getConfigManager() != null
                    && plugin.getConfigManager().shouldShowSyncMessages()) {
                    SchedulerUtils.runTask(plugin, player, () ->
                        player.sendMessage(messageManager.get("prefix") + " " + messageManager.get("load_failed")));
                }
            } finally {
                // Keep the guard up long enough for all runTask / runTaskLater callbacks
                // inside loadPlayer to finish applying data on the player's region thread.
                // Economy retry can take up to 25 ticks; add a 15-tick buffer → 40 ticks.
                SchedulerUtils.runTaskLater(plugin, player, () ->
                    plugin.completePlayerLoad(player.getUniqueId(), loadEpoch), 40L);
            }
        }, 1L);

        if (plugin.getNmsHandler() != null) {
            SchedulerUtils.runTaskLater(plugin, player, () -> {
                if (player.isOnline() && plugin.isCurrentLoadEpoch(player.getUniqueId(), loadEpoch)) {
                    plugin.getNmsHandler().handlePlayerJoinAdvancements(player);
                }
            }, 2L);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (plugin.isMaintenanceMode()) return;
        Player player = event.getPlayer();
        lastXpSaveTime.remove(player.getUniqueId());

        // Capture and clear the loading flag atomically before any decision.
        boolean wasLoading = plugin.isPlayerLoading(player.getUniqueId());
        if (wasLoading) {
            plugin.cancelPlayerLoad(player.getUniqueId());
        } else {
            plugin.setPlayerLoading(player.getUniqueId(), false);
        }

        // If the player quit (or was kicked) before their data finished loading,
        // the DB still holds the correct data from their last session.
        // Saving the current (default/empty) inventory would corrupt that record.
        if (wasLoading) {
            plugin.logDebug("Quit save skipped for " + player.getName()
                + " — disconnected during load phase; DB record left untouched.");
            if (plugin.getNmsHandler() != null) {
                plugin.getNmsHandler().handlePlayerQuitAdvancements(player);
            }
            return;
        }

        // If a /server switch was just initiated, the pre-switch save already wrote
        // the correct data and the inventory was cleared on purpose (anti-dupe).
        // Saving the cleared state would overwrite the correct record.
        if (plugin.isPlayerSwitchingServer(player.getUniqueId())) {
            plugin.setPlayerSwitchingServer(player.getUniqueId(), false);
            plugin.logDebug("Quit save skipped for " + player.getName()
                + " — server switch in progress; DB record left untouched.");
            if (plugin.getNmsHandler() != null) {
                plugin.getNmsHandler().handlePlayerQuitAdvancements(player);
            }
            return;
        }

        // Save data synchronously so the database is updated before the player
        // joins another server. Using an async task here can lead to race
        // conditions when switching servers quickly via BungeeCord.
        try {
            long startTime = System.currentTimeMillis();
            boolean saved = dbManager.savePlayer(player);
            long endTime = System.currentTimeMillis();
            plugin.getProfileManager().record("PlayerQuit-Save", endTime - startTime);

            if (saved && endTime - startTime > 1000) {
                plugin.getLogger().warning("Slow save detected for " + player.getName()
                    + ": " + (endTime - startTime) + "ms");
            }
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to save data for " + player.getName() + ": " + e.getMessage());
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Stack trace:", e);
        }

        if (plugin.getNmsHandler() != null) {
            plugin.getNmsHandler().handlePlayerQuitAdvancements(player);
        }
    }
    
    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        if (!plugin.getConfig().getBoolean("autosave.on_world_change", true)) return;

        Player player = event.getPlayer();
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("World-change save skipped for " + player.getName() + " — still loading data");
            return;
        }

        SchedulerUtils.runTaskAsync(plugin, () -> {
            try {
                dbManager.savePlayer(player);
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to save data for " + player.getName()
                    + " on world change: " + e.getMessage());
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerExpChange(PlayerExpChangeEvent event) {
        if (event.getAmount() == 0) {
            return;
        }

        queueImmediateXpSave(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerLevelChange(PlayerLevelChangeEvent event) {
        if (event.getOldLevel() == event.getNewLevel()) {
            return;
        }

        queueImmediateXpSave(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEnchantItem(EnchantItemEvent event) {
        queueImmediateXpSave(event.getEnchanter());
    }
    
    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!plugin.getConfig().getBoolean("autosave.on_death", true)) return;

        Player player = event.getEntity();
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("Death save skipped for " + player.getName() + " — still loading data");
            return;
        }

        SchedulerUtils.runTaskAsync(plugin, () -> {
            try {
                dbManager.savePlayer(player);
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to save data for " + player.getName()
                    + " on death: " + e.getMessage());
            }
        });
        
        // Schedule a delayed save after respawn to ensure death state is saved
        // This prevents potion effects from being restored after death
        SchedulerUtils.runTaskLater(plugin, player, () -> {
            if (player.isOnline()) {
                // Clear any potion effects that might have been restored
                // This ensures death clears effects as expected
                player.getActivePotionEffects().clear();
            }
        }, 1L);
    }
    
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerKick(PlayerKickEvent event) {
        if (!plugin.getConfig().getBoolean("autosave.on_kick", true)) return;

        Player player = event.getPlayer();

        // Kicked during loading → data not yet applied, DB record is still correct.
        // onPlayerQuit will also fire after this event and contains the same guard.
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("Kick save skipped for " + player.getName() + " — still loading data");
            return;
        }

        plugin.logDebug("Player " + player.getName() + " was kicked, saving data");

        try {
            long startTime = System.currentTimeMillis();
            dbManager.savePlayer(player);
            long endTime = System.currentTimeMillis();
            plugin.logDebug("Saved data for kicked player " + player.getName()
                + " in " + (endTime - startTime) + "ms");
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to save data for kicked player " + player.getName() + ": " + e.getMessage());
        }
    }
    
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (!plugin.getConfig().getBoolean("autosave.on_server_switch", true)) return;

        if (event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN) return;

        Player player = event.getPlayer();

        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("Teleport save skipped for " + player.getName() + " — still loading data");
            return;
        }

        if (event.getTo() != null && event.getTo().getWorld() != null) {
            plugin.logDebug("Player " + player.getName() + " teleported via plugin, saving data");
            try {
                long startTime = System.currentTimeMillis();
                dbManager.savePlayer(player);
                plugin.logDebug("Saved data for teleporting player " + player.getName()
                    + " in " + (System.currentTimeMillis() - startTime) + "ms");
            } catch (Exception e) {
                plugin.getLogger().severe("Failed to save data for teleporting player " + player.getName() + ": " + e.getMessage());
            }
        }
    }
    
    /**
     * Handle player respawn - Respawn to Lobby feature
     * Sends player to lobby server after death if enabled
     */
    @EventHandler(priority = EventPriority.NORMAL)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        // Check if respawn to lobby is enabled
        if (!plugin.getConfig().getBoolean("respawn_to_lobby.enabled", false)) {
            return;
        }
        
        // Check if BungeeCord integration is enabled (required for server switching)
        if (!plugin.isBungeecordIntegrationEnabled()) {
            plugin.getLogger().warning("Respawn to lobby is enabled but BungeeCord integration is disabled. " +
                "Please enable BungeeCord integration in config.yml");
            return;
        }
        
        Player player = event.getPlayer();
        String lobbyServer = plugin.getConfig().getString("respawn_to_lobby.server", "lobby");
        
        // Check if current server is already the lobby server
        String currentServerId = plugin.getConfig().getString("server.id", "default");
        if (currentServerId.equalsIgnoreCase(lobbyServer)) {
            plugin.logDebug("Player " + player.getName() + " is already on lobby server, skipping respawn transfer");
            return;
        }
        
        // Skip if data is still loading — DB already has the correct state
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("Respawn-to-lobby save skipped for " + player.getName() + " — still loading data");
            return;
        }

        plugin.logDebug("Saving data for " + player.getName() + " before respawn to lobby");
        SchedulerUtils.runTaskAsync(plugin, () -> {
            try {
                boolean saved = dbManager.savePlayer(player);
                if (saved) {
                    plugin.logDebug("Data saved for " + player.getName() + " before respawn to lobby");
                } else {
                    plugin.getLogger().warning("Failed to save data for " + player.getName() + " before respawn to lobby");
                }
                
                // Transfer player to lobby server after save completes
                SchedulerUtils.runTask(plugin, player, () -> {
                    if (player.isOnline()) {
                        plugin.getLogger().info("Transferring " + player.getName() + " to lobby server '" + lobbyServer + "' after respawn");
                        plugin.connectPlayerToServer(player, lobbyServer);
                    }
                });
            } catch (Exception e) {
                plugin.getLogger().severe("Error saving data for " + player.getName() + " before respawn to lobby: " + e.getMessage());
                plugin.getLogger().log(java.util.logging.Level.SEVERE, "Stack trace:", e);
            }
        });
    }

    private void queueImmediateXpSave(Player player) {
        if (!plugin.isSyncXp() || !plugin.getConfig().getBoolean("autosave.on_xp_change", true)) {
            return;
        }
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            plugin.logDebug("XP save skipped for " + player.getName() + " — still loading data");
            return;
        }

        long now = System.currentTimeMillis();
        Long lastSave = lastXpSaveTime.get(player.getUniqueId());
        if (lastSave != null && now - lastSave < XP_SAVE_DEBOUNCE_MS) {
            return;
        }

        lastXpSaveTime.put(player.getUniqueId(), now);
        SchedulerUtils.runTaskAsync(plugin, () -> {
            try {
                dbManager.savePlayer(player);
            } catch (Exception e) {
                plugin.getLogger().warning("Failed immediate XP autosave for " + player.getName() + ": " + e.getMessage());
            }
        });
    }
}
