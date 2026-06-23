package com.example.playerdatasync.core;

import org.bukkit.plugin.java.JavaPlugin;

public final class PlayerDataSyncBootstrap extends JavaPlugin {

    private PlayerDataSync delegate;

    @Override
    public void onLoad() {
        LibraryLoader.load(this);

        delegate = new PlayerDataSync();
        PluginInjector.inject(delegate, this);
        PlayerDataSync.setInstance(delegate);
    }

    @Override
    public void onEnable() {
        if (delegate != null) {
            delegate.onEnable();
        }
    }

    @Override
    public void onDisable() {
        if (delegate != null) {
            delegate.onDisable();
        }
    }
}
