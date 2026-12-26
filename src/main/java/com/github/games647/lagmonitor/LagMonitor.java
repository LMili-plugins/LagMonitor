package com.github.games647.lagmonitor;

import com.github.games647.lagmonitor.command.EnvironmentCommand;
import com.github.games647.lagmonitor.command.GraphCommand;
import com.github.games647.lagmonitor.command.HelpCommand;
import com.github.games647.lagmonitor.command.MbeanCommand;
import com.github.games647.lagmonitor.command.MonitorCommand;
import com.github.games647.lagmonitor.command.NativeCommand;
import com.github.games647.lagmonitor.command.NetworkCommand;
import com.github.games647.lagmonitor.command.PaginationCommand;
import com.github.games647.lagmonitor.command.StackTraceCommand;
import com.github.games647.lagmonitor.command.VmCommand;
import com.github.games647.lagmonitor.command.dump.FlightCommand;
import com.github.games647.lagmonitor.command.dump.HeapCommand;
import com.github.games647.lagmonitor.command.dump.ThreadCommand;
import com.github.games647.lagmonitor.command.minecraft.PingCommand;
import com.github.games647.lagmonitor.command.minecraft.SystemCommand;
import com.github.games647.lagmonitor.command.minecraft.TPSCommand;
import com.github.games647.lagmonitor.command.minecraft.TasksCommand;
import com.github.games647.lagmonitor.command.timing.PaperTimingsCommand;
import com.github.games647.lagmonitor.command.timing.SpigotTimingsCommand;
import com.github.games647.lagmonitor.lmili.scheduler.Cancellable;
import com.github.games647.lagmonitor.lmili.scheduler.PlatformDetector;
import com.github.games647.lagmonitor.lmili.scheduler.SchedulerAdapter;
import com.github.games647.lagmonitor.listener.BlockingConnectionSelector;
import com.github.games647.lagmonitor.listener.GraphListener;
import com.github.games647.lagmonitor.listener.PageManager;
import com.github.games647.lagmonitor.listener.ThreadSafetyListener;
import com.github.games647.lagmonitor.logging.ForwardingLoggerFactory;
import com.github.games647.lagmonitor.storage.MonitorSaveTask;
import com.github.games647.lagmonitor.storage.NativeSaveTask;
import com.github.games647.lagmonitor.storage.Storage;
import com.github.games647.lagmonitor.storage.TPSSaveTask;
import com.github.games647.lagmonitor.task.IODetectorTask;
import com.github.games647.lagmonitor.task.PingManager;
import com.github.games647.lagmonitor.task.TPSHistoryTask;
import com.github.games647.lagmonitor.threading.BlockingActionManager;
import com.github.games647.lagmonitor.threading.BlockingSecurityManager;
import com.github.games647.lagmonitor.threading.Injectable;
import com.github.games647.lagmonitor.traffic.TrafficReader;

import java.net.ProxySelector;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

public class LagMonitor extends JavaPlugin {

    private static final int DETECTION_THRESHOLD = 10;
    private static final int HOURS_PER_DAY = 24;
    private static final int MINUTES_PER_HOUR = 60;
    private static final int SECONDS_PER_MINUTE = 60;

    private final BlockingActionManager actionManager = new BlockingActionManager(this);
    private final PageManager pageManager = new PageManager();
    private final TPSHistoryTask tpsHistoryTask = new TPSHistoryTask();
    private final NativeManager nativeData = new NativeManager(getLogger(), getDataFolder().toPath());

    private SchedulerAdapter scheduler;
    private final List<Cancellable> scheduledTasks = new ArrayList<>();

    private PingManager pingManager;
    private TrafficReader trafficReader;
    private Cancellable blockDetectionTask;
    private Cancellable monitorTask;

    @Override
    public void onLoad() {
        ForwardingLoggerFactory.PARENT_LOGGER = getLogger();

        nativeData.setupNativeAdapter();
    }

    @Override
    public void onEnable() {
        // LMili port: all scheduling goes through the universal adapter
        // (BukkitScheduler / Folia region schedulers / LMili unified
        // scheduling); never create own threads or timers.
        scheduler = PlatformDetector.createAdapter(this);
        getLogger().info("[LagMonitor] platform=" + scheduler.platform());

        saveDefaultConfig();

        if (Files.notExists(getDataFolder().toPath().resolve("default.jfc"))) {
            saveResource("default.jfc", false);
        }

        try {
            pingManager = new PingManager(scheduler);
        } catch (ReflectiveOperationException reflectiveEx) {
            getLogger().log(Level.SEVERE, "Cannot initialize ping manager", reflectiveEx);
        }

        //register schedule tasks
        scheduledTasks.add(scheduler.runRepeating(tpsHistoryTask, 20L, TPSHistoryTask.RUN_INTERVAL));
        if (pingManager != null) {
            scheduledTasks.add(scheduler.runRepeating(pingManager, 20L, PingManager.PING_INTERVAL));
        }

        //register listeners
        PluginManager pluginManager = getServer().getPluginManager();
        pluginManager.registerEvents(new GraphListener(), this);
        pluginManager.registerEvents(pageManager, this);
        if (pingManager != null) {
            pluginManager.registerEvents(pingManager, this);

            //add the player to the list in the case the plugin is loaded at runtime
            Bukkit.getOnlinePlayers().forEach(pingManager::addPlayer);
        }

        if (getConfig().getBoolean("traffic-counter")) {
            try {
                trafficReader = new TrafficReader(this, scheduler);
            } catch (Exception ex) {
                getLogger().log(Level.SEVERE, "Failed to initialize packet reader", ex);
            }
        }

        if (getConfig().getBoolean("thread-safety-check")) {
            pluginManager.registerEvents(new ThreadSafetyListener(actionManager), this);
        }

        if (getConfig().getBoolean("thread-block-detection")) {
            // Was a java.util.Timer polling every DETECTION_THRESHOLD ms;
            // the adapter's finest period is 1 tick (50 ms) and own threads
            // are not allowed on LMili, so poll asynchronously every tick.
            // Folia/LMili have no single main thread: this watches the
            // global/unified thread only, not the region tick threads.
            scheduler.runGlobal(() -> {
                IODetectorTask detectorTask = new IODetectorTask(actionManager, Thread.currentThread());
                blockDetectionTask = scheduler.runAsyncRepeating(detectorTask, 1L, 1L);
            });
        }

        if (getConfig().getBoolean("monitor-database")) {
            setupMonitoringDatabase();
        }

        if (getConfig().getBoolean("socket-block-detection")) {
            scheduler.runGlobal(() -> new BlockingConnectionSelector(actionManager).inject());
        }

        if (getConfig().getBoolean("securityMangerBlockingCheck")) {
            if (Runtime.version().feature() < 17) {
                scheduler.runGlobal(() -> new BlockingSecurityManager(actionManager).inject());
            }
        }

        registerCommands();
    }

    private void setupMonitoringDatabase() {
        try {
            String host = getConfig().getString("host");
            int port = getConfig().getInt("port");
            String database = getConfig().getString("database");
            boolean useSSL = getConfig().getBoolean("useSSL");

            String username = getConfig().getString("username");
            String password = getConfig().getString("password");
            String tablePrefix = getConfig().getString("tablePrefix");
            Storage storage = new Storage(getLogger(), host, port, database, useSSL, username, password, tablePrefix);
            storage.createTables();

            scheduledTasks.add(scheduler.runAsyncRepeating(new TPSSaveTask(tpsHistoryTask, storage), 20L,
                     getConfig().getInt("tps-save-interval") * 20L));
            //this can run async because it runs independently of the main thread
            scheduledTasks.add(scheduler.runAsyncRepeating(new MonitorSaveTask(this, storage),
                    20L, getConfig().getInt("monitor-save-interval") * 20L));
            scheduledTasks.add(scheduler.runAsyncRepeating(new NativeSaveTask(this, storage),
                    20L, getConfig().getInt("native-save-interval") * 20L));
        } catch (SQLException sqlEx) {
            getLogger().log(Level.SEVERE, "Failed to setup monitoring database", sqlEx);
        }
    }

    @Override
    public void onDisable() {
        if (trafficReader != null) {
            trafficReader.close();
            trafficReader = null;
        }

        close(blockDetectionTask);
        blockDetectionTask = null;

        close(monitorTask);
        monitorTask = null;

        // Bukkit/Folia cancel plugin tasks on disable; cancel explicitly so
        // LMili unified-scheduler tasks do not outlive the plugin either.
        scheduledTasks.forEach(this::close);
        scheduledTasks.clear();

        //restore the security manager
        SecurityManager securityManager = System.getSecurityManager();
        if (securityManager instanceof BlockingSecurityManager) {
            ((Injectable) securityManager).restore();
        }

        ProxySelector proxySelector = ProxySelector.getDefault();
        if (proxySelector instanceof BlockingConnectionSelector) {
            ((Injectable) proxySelector).restore();
        }
    }

    private void close(Cancellable task) {
        if (task != null) {
            task.cancel();
        }
    }

    public SchedulerAdapter scheduler() {
        return scheduler;
    }

    public PageManager getPageManager() {
        return pageManager;
    }

    public Cancellable getMonitorTask() {
        return monitorTask;
    }

    public void setMonitorTask(Cancellable monitorTask) {
        this.monitorTask = monitorTask;
    }

    public TrafficReader getTrafficReader() {
        return trafficReader;
    }

    public TPSHistoryTask getTpsHistoryTask() {
        return tpsHistoryTask;
    }

    public Optional<PingManager> getPingManager() {
        return Optional.ofNullable(pingManager);
    }

    public NativeManager getNativeData() {
        return nativeData;
    }

    private void registerCommands() {
        getCommand(getName()).setExecutor(new HelpCommand(this));

        getCommand("ping").setExecutor(new PingCommand(this));
        getCommand("stacktrace").setExecutor(new StackTraceCommand(this));
        getCommand("thread").setExecutor(new ThreadCommand(this));
        getCommand("tpshistory").setExecutor(new TPSCommand(this));
        getCommand("mbean").setExecutor(new MbeanCommand(this));
        getCommand("system").setExecutor(new SystemCommand(this));
        getCommand("env").setExecutor(new EnvironmentCommand(this));
        getCommand("monitor").setExecutor(new MonitorCommand(this));
        getCommand("graph").setExecutor(new GraphCommand(this));
        getCommand("native").setExecutor(new NativeCommand(this));
        getCommand("vm").setExecutor(new VmCommand(this));
        getCommand("tasks").setExecutor(new TasksCommand(this));
        getCommand("heap").setExecutor(new HeapCommand(this));
        getCommand("lagpage").setExecutor(new PaginationCommand(this));
        getCommand("jfr").setExecutor(new FlightCommand(this));
        getCommand("network").setExecutor(new NetworkCommand(this));

        PluginCommand timing = getCommand("timing");
        try {
            //paper moved to class to package co.aikar.timings
            Class.forName("co.aikar.timings.Timing");
            timing.setExecutor(new PaperTimingsCommand(this));
        } catch (ClassNotFoundException e) {
            timing.setExecutor(new SpigotTimingsCommand(this));
        }
    }

    public static String formatDuration(Duration duration) {
        long seconds = duration.getSeconds();
        return String.format("'%d' days '%d' hours '%d' minutes '%d' seconds'",
                duration.toDays(),
                duration.toHours() % HOURS_PER_DAY,
                duration.toMinutes() % MINUTES_PER_HOUR,
                duration.getSeconds() % SECONDS_PER_MINUTE);
    }
}
