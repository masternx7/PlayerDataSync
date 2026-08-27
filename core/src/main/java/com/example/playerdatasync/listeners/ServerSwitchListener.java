package com.example.playerdatasync.listeners;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;

import com.example.playerdatasync.core.PlayerDataSync;
import com.example.playerdatasync.database.DatabaseManager;
import com.example.playerdatasync.managers.MessageManager;
import com.example.playerdatasync.utils.SchedulerUtils;

/**
 * Handles server switch requests that originate from in-game commands.
 * This ensures player data is safely stored before a BungeeCord transfer
 * and prevents duplication by clearing the inventory only after a successful save.
 */
public class ServerSwitchListener implements Listener {
    private final PlayerDataSync plugin;
    private final DatabaseManager databaseManager;
    private final MessageManager messageManager;

    public ServerSwitchListener(PlayerDataSync plugin, DatabaseManager databaseManager) {
        this.plugin = plugin;
        this.databaseManager = databaseManager;
        this.messageManager = plugin.getMessageManager();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onServerSwitchCommand(PlayerCommandPreprocessEvent event) {
        if (!plugin.isBungeecordIntegrationEnabled()) {
            return;
        }

        String rawMessage = event.getMessage();
        if (rawMessage == null || rawMessage.isEmpty()) {
            return;
        }

        String trimmed = rawMessage.trim();
        if (!trimmed.startsWith("/")) {
            return;
        }

        String[] parts = trimmed.split("\\s+");
        if (parts.length == 0) {
            return;
        }

        String baseCommand = parts[0].startsWith("/") ? parts[0].substring(1) : parts[0];
        if (!baseCommand.equalsIgnoreCase("server")) {
            return;
        }

        Player player = event.getPlayer();
        if (plugin.isPlayerLoading(player.getUniqueId())) {
            event.setCancelled(true);
            plugin.logDebug("Server switch ignored for " + player.getName() + " — still loading data");
            player.sendMessage(messageManager.get("prefix") + " "
                + messageManager.get("sync_failed").replace("{error}", "Your data is still loading. Please wait."));
            return;
        }

        if (parts.length < 2) {
            player.sendMessage(messageManager.get("prefix") + " "
                + messageManager.get("invalid_syntax").replace("{usage}", "/server <server>"));
            return;
        }

        String targetServer = parts[1];
        event.setCancelled(true);

        if (plugin.getConfigManager() != null && plugin.getConfigManager().shouldShowSyncMessages() 
            && player.hasPermission("playerdatasync.message.show.saving")) {
            player.sendMessage(messageManager.get("prefix") + " " + messageManager.get("server_switch_save"));
        }

        SchedulerUtils.runTaskAsync(plugin, () -> {
            boolean saveSuccessful = databaseManager.savePlayer(player);

            SchedulerUtils.runTask(plugin, player, () -> {
                if (!player.isOnline()) {
                    return;
                }

                if (saveSuccessful) {
                    if (plugin.getConfigManager() != null && plugin.getConfigManager().shouldShowSyncMessages()
                        && player.hasPermission("playerdatasync.message.show.saving")) {
                        player.sendMessage(messageManager.get("prefix") + " " + messageManager.get("server_switch_saved"));
                    }

                    player.getInventory().clear();
                    player.getInventory().setArmorContents(new ItemStack[player.getInventory().getArmorContents().length]);
                    if (plugin.getNmsHandler() != null) {
                        plugin.getNmsHandler().setItemInOffHand(player, null);
                    }
                    player.updateInventory();

                    // Mark the player as mid-switch so that the upcoming PlayerQuitEvent
                    // (fired when BungeeCord drops the connection) does NOT save the now-
                    // cleared inventory and overwrite the good DB record we just wrote.
                    plugin.setPlayerSwitchingServer(player.getUniqueId(), true);
                    plugin.connectPlayerToServer(player, targetServer);
                } else if (plugin.getConfigManager() != null && plugin.getConfigManager().shouldShowSyncMessages()
                    && player.hasPermission("playerdatasync.message.show.errors")) {
                    player.sendMessage(messageManager.get("prefix") + " "
                        + messageManager.get("sync_failed").replace("{error}", "Unable to save data before server switch."));
                }
            });
        });
    }
}
