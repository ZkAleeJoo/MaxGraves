package org.zkaleejoo;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.zkaleejoo.scheduler.ScheduledTask;
import org.zkaleejoo.scheduler.SchedulerAdapter;
import org.zkaleejoo.scheduler.SchedulerAdapterFactory;
import org.bstats.bukkit.Metrics;
import org.zkaleejoo.commands.InfoMenuManager;
import org.zkaleejoo.commands.MainCommand;
import org.zkaleejoo.config.CustomConfig;
import org.zkaleejoo.config.MainConfigManager;
import org.zkaleejoo.grave.GraveManager;
import org.zkaleejoo.listeners.GraveListener;
import org.zkaleejoo.listeners.PlayerJoinListener;
import org.zkaleejoo.storage.GraveStorage;
import org.zkaleejoo.storage.SqliteGraveStorage;
import org.zkaleejoo.utils.MessageUtils;
import org.zkaleejoo.utils.UpdateChecker;

public final class MaxGraves extends JavaPlugin {

    public static final String UPDATE_DOWNLOAD_URL = "https://modrinth.com/plugin/maxgraves";
    private static final int BSTATS_PLUGIN_ID = 31607;
    private static final long UPDATE_CHECK_INTERVAL_TICKS = 20L * 60L * 60L * 5L;

    private MainConfigManager mainConfigManager;
    private GraveStorage graveStorage;
    private GraveManager graveManager;
    private InfoMenuManager infoMenuManager;
    private String latestVersion;
    private Metrics metrics;
    private ScheduledTask updateCheckTask;
    private SchedulerAdapter schedulerAdapter;

    // PLUGIN ENCIENDE
    @Override
    public void onEnable() {
        schedulerAdapter = SchedulerAdapterFactory.createAdapter(this);

        CustomConfig initialConfig = new CustomConfig("config.yml", null, this, false);
        initialConfig.registerConfig();

        mainConfigManager = new MainConfigManager(this);
        syncMetricsState();

        Path databasePath = SqliteGraveStorage.resolveDatabasePath(
                getDataFolder().toPath(),
                mainConfigManager.getStorageSqliteFile(),
                getLogger());
        graveStorage = new SqliteGraveStorage(databasePath, getLogger());
        try {
            graveStorage.initialize();
        } catch (SQLException ex) {
            getLogger().log(Level.SEVERE,
                    "Failed to initialize SQLite grave database at " + databasePath
                            + ". Disabling MaxGraves to protect player inventories.",
                    ex);
            graveStorage.close();
            graveStorage = null;
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        graveManager = new GraveManager(this, graveStorage);
        graveManager.loadPersistedGraves();
        infoMenuManager = new InfoMenuManager(this);

        MainCommand mainCommand = new MainCommand(this);
        registerCommand("maxgraves", mainCommand, mainCommand);

        getServer().getPluginManager().registerEvents(new GraveListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerJoinListener(this), this);

        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5   _____      _____  ____  _____________________    _________   _______________ _________"));
        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5  /     \\    /  _  \\ \\   \\/  /  _____/\\______   \\  /  _  \\   \\ /   /\\_   _____//   _____/"));
        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5 /  \\ /  \\  /  /_\\  \\ \\     /   \\  ___ |       _/ /  /_\\  \\   Y   /  |    __)_ \\_____  \\ "));
        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5/    Y    \\/    |    \\/     \\    \\_\\  \\|    |   \\/    |    \\     /   |        \\/        \\"));
        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5\\____|__  /\\____|__  /___/\\  \\______  /|____|_  /\\____|__  /\\___/   /_______  /_______  /"));
        Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                "&5&lMaxGraves &8» &5        \\/         \\/      \\_/      \\/        \\/         \\/                 \\/        \\/ "));

        Bukkit.getConsoleSender().sendMessage(MessageUtils
                .getColoredMessage("&5&lMaxGraves &8» &fThe plugin was activated successfully"));

        startUpdateChecks();
    }

    @Override
    public void onDisable() {
        if (updateCheckTask != null) {
            updateCheckTask.cancel();
            updateCheckTask = null;
        }

        if (metrics != null) {
            metrics.shutdown();
            metrics = null;
        }

        if (graveManager != null) {
            graveManager.shutdown();
            graveManager = null;
        }

        if (graveStorage != null) {
            graveStorage.close();
            graveStorage = null;
        }

        Bukkit.getConsoleSender().sendMessage(
                MessageUtils.getColoredMessage("&5&lMaxGraves &8» &cThe plugin was deactivated successfully"));
    }

    @SuppressWarnings("null")
    private void registerCommand(String name, org.bukkit.command.CommandExecutor executor,
            org.bukkit.command.TabCompleter tabCompleter) {
        org.bukkit.command.PluginCommand command = getCommand(name);
        if (command == null) {
            getLogger().warning("Command \"" + name + "\" is missing in plugin.yml.");
            return;
        }
        command.setExecutor(executor);
        if (tabCompleter != null) {
            command.setTabCompleter(tabCompleter);
        }
    }

    public MainConfigManager getConfigManager() {
        return mainConfigManager;
    }

    public SchedulerAdapter getSchedulerAdapter() {
        return schedulerAdapter;
    }

    public GraveManager getGraveManager() {
        return graveManager;
    }

    public InfoMenuManager getInfoMenuManager() {
        return infoMenuManager;
    }

    private void checkUpdates() {
        if (!getConfigManager().isUpdateCheckEnabled()) {
            return;
        }

        new UpdateChecker(this).getVersion(version -> {
            if (this.getPluginMeta().getVersion().equalsIgnoreCase(version)) {
                this.latestVersion = null;
                Bukkit.getConsoleSender().sendMessage(MessageUtils.getColoredMessage(
                        "&5&lMaxGraves &8» &fA check for updates was performed and nothing was found."));
            } else {
                this.latestVersion = version;

                Bukkit.getConsoleSender()
                        .sendMessage(MessageUtils
                                .getColoredMessage("&5&lMaxGraves &8» &f&lNEW VERSION: &7" + UPDATE_DOWNLOAD_URL));
            }
        });
    }

    private void startUpdateChecks() {
        if (updateCheckTask != null) {
            updateCheckTask.cancel();
            updateCheckTask = null;
        }

        if (!getConfigManager().isUpdateCheckEnabled()) {
            latestVersion = null;
            return;
        }

        checkUpdates();
        updateCheckTask = schedulerAdapter.runTimer(this::checkUpdates,
                UPDATE_CHECK_INTERVAL_TICKS, UPDATE_CHECK_INTERVAL_TICKS);
    }

    private void syncMetricsState() {
        if (SchedulerAdapterFactory.isFolia()) {
            return;
        }

        if (getConfigManager().isBStatsEnabled()) {
            if (metrics == null) {
                metrics = new Metrics(this, BSTATS_PLUGIN_ID);
            }
            return;
        }

        if (metrics != null) {
            metrics.shutdown();
            metrics = null;
        }
    }

    public void reloadPluginState() {
        getConfigManager().reloadConfig();
        getGraveManager().reloadSettings();
        syncMetricsState();
        startUpdateChecks();
    }

    public String getLatestVersion() {
        return latestVersion;
    }

}
