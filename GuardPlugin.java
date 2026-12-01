package com.progamermc.guard;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

public final class GuardPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        saveDefaultConfig();
        Guard guard = new Guard(this);
        getServer().getPluginManager().registerEvents(guard, this);
        PluginCommand cmd = getCommand("guard");
        if (cmd != null) { cmd.setExecutor(guard); cmd.setTabCompleter(guard); }
    }
}
