package dev.example.whitelistsync;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.StringUtil;

import dev.example.sync.SyncStatus;
import dev.example.sync.store.StoreException;
import dev.example.sync.store.StoreRegistry;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncEntry;
import dev.example.sync.store.SyncStore;

import net.kyori.adventure.text.Component;

/**
 * Shared whitelist synchronization.
 *
 * Bukkit whitelist reads and writes happen on the main server thread. Database
 * operations run on a dedicated single worker thread, through the
 * backend-neutral {@link SyncStore}; the concrete database is chosen by
 * {@code database-type} in config.yml.
 *
 * Not final only because MockBukkit subclasses it in tests.
 */
public class WhitelistSyncPlugin extends JavaPlugin {

    private static final long FLUSH_TIMEOUT_SECONDS = 5L;

    private final AtomicBoolean cycleRunning = new AtomicBoolean(false);
    private final AtomicLong lastSuccessfulSync = new AtomicLong(0L);
    private final StoreRegistry storeRegistry = StoreRegistry.withDefaults();

    /**
     * The entries as of the last time this server and the database agreed, plus
     * the changes published since. Whatever differs from it locally was changed
     * by an admin here and still has to be published.
     */
    private volatile Set<UUID> baseline;
    /** Whether no cycle has completed since the start or the last reload. */
    private volatile boolean firstSync;
    private volatile String lastError = "Not connected yet";
    private volatile SyncStore store;
    private volatile boolean storeInitialized;
    private final Set<String> reportedRows = ConcurrentHashMap.newKeySet();

    private ExecutorService databaseExecutor;
    private BukkitTask pollTask;

    private StoreSettings storeSettings;
    private String serverId;
    private int intervalSeconds;
    private boolean verbose;
    private boolean kickRemovedPlayers;
    private int dbBatchSize;
    private int applyBatchSize;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        String problem = ConfigFile.problem(configFile());

        if (problem != null) {
            getLogger().severe(
                    problem + ". The file was left as it is. WhitelistSync is "
                    + "disabled and the whitelist is not synced; fix the file "
                    + "and restart the server."
            );
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        loadSettings();

        databaseExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(
                    runnable,
                    "WhitelistSync-DB"
            );
            thread.setDaemon(true);
            return thread;
        });

        // From here on every edit is a change to publish, even if the database
        // cannot be reached yet.
        baseline = currentUsernames().keySet();
        firstSync = true;
        cycleRunning.set(false);

        connectStore();
        startPolling();

        getLogger().info(
                "WhitelistSync enabled; initial sync will run shortly."
        );
    }

    @Override
    public void onDisable() {
        if (pollTask != null) {
            pollTask.cancel();
        }

        flushPendingChanges();

        if (databaseExecutor != null) {
            databaseExecutor.shutdownNow();
        }

        SyncStore current = store;

        if (current != null) {
            current.close();
        }
    }

    /**
     * Publishes local changes made since the last cycle, so a removal made just
     * before shutdown is not reverted by the next start. Blocks the main thread
     * for at most {@link #FLUSH_TIMEOUT_SECONDS}.
     */
    private void flushPendingChanges() {
        if (databaseExecutor == null) {
            return;
        }

        Map<UUID, String> usernames = currentUsernames();
        WhitelistReconciler.Plan changes = WhitelistReconciler.localChanges(
                baseline,
                usernames.keySet()
        );

        if (changes.toAdd().isEmpty() && changes.toRemove().isEmpty()) {
            return;
        }

        try {
            databaseExecutor.submit(() -> {
                publishChanges(readyStore(), changes, usernames);
                return null;
            }).get(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            getLogger().warning(
                    "Timed out publishing pending whitelist changes before "
                    + "shutdown. Check these after the restart: "
                    + describe(changes)
            );
        } catch (ExecutionException exception) {
            getLogger().warning(
                    "Could not publish pending whitelist changes before "
                    + "shutdown: " + exception.getCause().getMessage()
                    + ". Repeat them after the restart: " + describe(changes)
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static String describe(WhitelistReconciler.Plan changes) {
        return Stream.concat(
                changes.toAdd().stream().map(uuid -> "add " + uuid),
                changes.toRemove().stream().map(uuid -> "remove " + uuid)
        ).collect(Collectors.joining(", "));
    }

    private File configFile() {
        return new File(getDataFolder(), "config.yml");
    }

    private String loadOrCreateServerId() {
        String configuredId = getConfig()
                .getString("server-id", "")
                .trim();

        if (!configuredId.isEmpty()) {
            try {
                return UUID.fromString(configuredId).toString();
            } catch (IllegalArgumentException exception) {
                getLogger().warning(
                        "Invalid server-id in config.yml; generating a new ID."
                );
            }
        }

        String generatedId = UUID.randomUUID().toString();

        getConfig().set("server-id", generatedId);
        saveConfig();

        getLogger().info("Generated and saved server ID: " + generatedId);

        return generatedId;
    }

    private void loadSettings() {
        FileConfiguration config = getConfig();

        serverId = loadOrCreateServerId();
        storeSettings = storeSettings();

        intervalSeconds = Math.max(
                2,
                config.getInt("sync-interval-seconds", 5)
        );

        verbose = config.getBoolean("verbose-logging", true);
        kickRemovedPlayers = config.getBoolean("kick-removed-players", true);

        String startupMode = config.getString("startup-mode", "merge")
                .trim()
                .toLowerCase(Locale.ROOT);

        dbBatchSize = Math.max(
                100,
                config.getInt("db-batch-size", 1000)
        );

        applyBatchSize = Math.max(
                25,
                config.getInt("apply-batch-size", 200)
        );

        if (!startupMode.equals("merge")) {
            getLogger().warning(
                    "Unknown startup-mode '" + startupMode
                    + "'; using merge."
            );
        }
    }

    private StoreSettings storeSettings() {
        Map<String, Object> raw
                = new LinkedHashMap<>(getConfig().getValues(true));

        raw.put(
                StoreSettings.DATA_DIRECTORY,
                getDataFolder().getAbsolutePath()
        );

        return StoreSettings.fromFlat(raw);
    }

    /**
     * Replaces the store with the one selected by {@code database-type}. Never
     * throws: on failure the store stays {@code null} and every sync cycle
     * tries again.
     */
    private void connectStore() {
        SyncStore oldStore = store;

        store = null;
        lastError = null;

        if (oldStore != null) {
            oldStore.close();
        }

        try {
            createStore();
        } catch (Exception exception) {
            reportFailure(
                    Level.SEVERE,
                    "Database configuration error",
                    exception
            );
        }
    }

    private SyncStore createStore() throws StoreException {
        SyncStore created = storeRegistry.create(
                storeSettings,
                WhitelistSchema.SCHEMA
        );

        if (!isEnabled()) {
            created.close();
            throw new StoreException("The plugin has been disabled");
        }

        storeInitialized = false;
        store = created;
        getLogger().info("Using the " + created.type() + " backend.");

        return created;
    }

    /**
     * @return the store, created and initialized if it is not yet. Can block
     * on the network, so call it on the database thread.
     */
    private SyncStore readyStore() throws StoreException {
        SyncStore db = store;

        if (db == null) {
            db = createStore();
        }

        if (!storeInitialized) {
            db.initialize();
            storeInitialized = true;
        }

        return db;
    }

    /**
     * Logs a failure and shows it in the status. The same failure usually
     * repeats every cycle until the database is back, so only the first of a
     * series is logged in full.
     */
    private void reportFailure(
            Level level,
            String message,
            Exception exception
    ) {
        String cause = SyncStatus.describe(exception);
        boolean repeated = cause.equals(lastError);

        lastError = cause;

        if (!isEnabled()) {
            return; // interrupted by the shutdown
        }

        if (repeated) {
            getLogger().fine(message + " again: " + cause);
        } else {
            getLogger().log(level, message + ": " + cause, exception);
        }
    }

    /**
     * Ends a failed cycle. Without this the {@code cycleRunning} flag would
     * stay set and every later cycle would be skipped until a restart.
     */
    private void failCycle(String message, Exception exception) {
        reportFailure(Level.WARNING, message + "; will retry", exception);
        cycleRunning.set(false);
    }

    private void startPolling() {
        if (pollTask != null) {
            pollTask.cancel();
        }

        long periodTicks = Math.max(
                40L,
                intervalSeconds * 20L
        );

        pollTask = Bukkit.getScheduler().runTaskTimer(
                this,
                this::beginSync,
                40L,
                periodTicks
        );
    }

    private void beginSync() {
        if (!cycleRunning.compareAndSet(false, true)) {
            return;
        }

        // Capture Bukkit state on the main server thread.
        Map<UUID, String> localUsernames;

        try {
            localUsernames = currentUsernames();
        } catch (RuntimeException exception) {
            failCycle("Reading the local whitelist failed", exception);
            return;
        }

        Set<UUID> localSnapshot = localUsernames.keySet();

        try {
            databaseExecutor.execute(() -> {
                try {
                    SyncStore db = readyStore();
                    db.ping();

                    publishChanges(
                            db,
                            WhitelistReconciler.localChanges(
                                    baseline,
                                    localSnapshot
                            ),
                            localUsernames
                    );

                    Set<UUID> sharedActive = seedMissingPlayers(
                            db,
                            localUsernames,
                            fetchActiveUuids(db)
                    );

                    Bukkit.getScheduler().runTask(this, ()
                            -> applySharedWhitelist(
                                    sharedActive,
                                    localSnapshot,
                                    () -> finishCycle(sharedActive)
                            )
                    );
                } catch (Exception exception) {
                    // Re-create the schema on the next attempt; harmless if it
                    // exists, and heals a dropped table or a restored database.
                    storeInitialized = false;
                    failCycle(
                            "Database sync failed, the local whitelist was "
                            + "not reconciled",
                            exception
                    );
                }
            });
        } catch (RejectedExecutionException exception) {
            lastError = "Database executor is shutting down";
            cycleRunning.set(false);
        }
    }

    private void finishCycle(Set<UUID> sharedActive) {
        if (lastError != null) {
            getLogger().info("Whitelist sync is working again.");
        }

        baseline = sharedActive;
        firstSync = false;
        lastSuccessfulSync.set(System.currentTimeMillis());
        lastError = null;
        cycleRunning.set(false);
    }

    /**
     * Each published change joins the baseline at once. If the rest of the
     * cycle fails, publishing it again later could undo a newer change made on
     * another server.
     */
    private void publishChanges(
            SyncStore db,
            WhitelistReconciler.Plan changes,
            Map<UUID, String> usernames
    ) throws StoreException {
        Set<UUID> published = new HashSet<>(baseline);

        try {
            for (UUID uuid : changes.toAdd()) {
                publish(db, uuid, usernames.getOrDefault(uuid, ""), true);
                published.add(uuid);
            }

            for (UUID uuid : changes.toRemove()) {
                publish(db, uuid, "", false);
                published.remove(uuid);
            }
        } finally {
            baseline = published;
        }
    }

    /**
     * Publishes one whitelist change. A removal writes no fields, so the
     * stored username is kept; an addition records the current name when it
     * is known.
     */
    private void publish(
            SyncStore db,
            UUID uuid,
            String username,
            boolean active
    ) throws StoreException {
        Map<String, Object> fields = active && !username.isEmpty()
                ? Map.of(WhitelistSchema.USERNAME, username)
                : Map.of();

        db.publish(uuid.toString(), fields, active, serverId, "local-change");

        if (verbose) {
            getLogger().info(
                    "Published " + (active ? "ADD " : "REMOVE ")
                    + uuid + " to shared whitelist."
            );
        }
    }

    /** A bad row stays in the database, so it would be reported every cycle. */
    private void warnOnce(String message) {
        if (reportedRows.add(message)) {
            getLogger().warning(message);
        }
    }

    private Set<UUID> fetchActiveUuids(SyncStore db) throws StoreException {
        Set<UUID> active = new HashSet<>();

        for (SyncEntry entry : db.fetchActive(dbBatchSize)) {
            try {
                active.add(UUID.fromString(entry.key()));
            } catch (IllegalArgumentException exception) {
                warnOnce(
                        "Ignoring malformed UUID in database: "
                        + entry.key()
                );
            }
        }

        return active;
    }

    /**
     * @return whitelisted players by UUID; the name is empty when unknown
     */
    private Map<UUID, String> currentUsernames() {
        Map<UUID, String> result = new HashMap<>();

        for (OfflinePlayer player : Bukkit.getWhitelistedPlayers()) {
            result.put(
                    player.getUniqueId(),
                    player.getName() == null ? "" : player.getName()
            );
        }

        return result;
    }

    private void applySharedWhitelist(
            Set<UUID> shared,
            Set<UUID> localAtStart,
            Runnable onSuccess
    ) {
        try {
            Set<UUID> localNow = currentUsernames().keySet();

            WhitelistReconciler.Plan plan = WhitelistReconciler.plan(
                    shared,
                    localAtStart,
                    localNow
            );

            List<UUID> operations = new ArrayList<>(
                    plan.toAdd().size() + plan.toRemove().size()
            );

            operations.addAll(plan.toAdd());
            operations.addAll(plan.toRemove());

            if (!operations.isEmpty()) {
                getLogger().info(
                        "Whitelist reconciliation queued: add="
                        + plan.toAdd().size() + ", remove=" + plan.toRemove().size()
                );
            }

            applyBatch(operations, 0, plan.toAdd().size(), onSuccess);
        } catch (RuntimeException exception) {
            failCycle("Whitelist reconciliation failed", exception);
        }
    }

    /** Kicks a removed player, unless they could join again right away. */
    private void kickRemoved(UUID uuid) {
        if (!kickRemovedPlayers || !Bukkit.hasWhitelist()) {
            return;
        }

        Player player = Bukkit.getPlayer(uuid);

        if (player != null
                && !player.isOp()
                && !player.hasPermission("whitelist.bypass")) {
            player.kick(Component.text(
                    "You were removed from this server's whitelist."
            ));
        }
    }

    private void applyBatch(
            List<UUID> operations,
            int offset,
            int addCount,
            Runnable onSuccess
    ) {
        try {
            int end = Math.min(
                    offset + applyBatchSize,
                    operations.size()
            );

            for (int i = offset; i < end; i++) {
                UUID uuid = operations.get(i);
                boolean shouldWhitelist = i < addCount;

                Bukkit.getOfflinePlayer(uuid)
                        .setWhitelisted(shouldWhitelist);

                if (!shouldWhitelist) {
                    kickRemoved(uuid);
                }
            }

            if (end < operations.size()) {
                Bukkit.getScheduler().runTask(
                        this,
                        () -> applyBatch(
                                operations,
                                end,
                                addCount,
                                onSuccess
                        )
                );
            } else {
                onSuccess.run();
            }
        } catch (RuntimeException exception) {
            failCycle("Applying the shared whitelist failed", exception);
        }
    }

    /**
     * Adds local players that have no shared entry: this server's own players
     * on its first sync, later the ones lost with the table or a restored
     * backup. A removal leaves an inactive entry behind, which seeding does not
     * touch. Treating a lost entry as a removal would clear the whitelist on
     * every server.
     *
     * @return the active shared players, including those added
     */
    private Set<UUID> seedMissingPlayers(
            SyncStore db,
            Map<UUID, String> localUsernames,
            Set<UUID> sharedActive
    ) throws StoreException {
        Map<UUID, String> missing = new HashMap<>(localUsernames);
        missing.keySet().removeAll(sharedActive);

        if (missing.isEmpty()) {
            return sharedActive;
        }

        List<SyncEntry> entries = new ArrayList<>(missing.size());

        missing.forEach((uuid, username) -> entries.add(new SyncEntry(
                uuid.toString(),
                Map.of(WhitelistSchema.USERNAME, username)
        )));

        db.seedIfAbsent(
                entries,
                dbBatchSize,
                serverId,
                firstSync ? "startup-merge" : "restore-lost"
        );

        Set<UUID> updated = fetchActiveUuids(db);
        missing.keySet().retainAll(updated);

        if (!missing.isEmpty()) {
            if (firstSync) {
                getLogger().info(
                        "Added " + missing.size()
                        + " local player(s) to the shared database."
                );
            } else {
                getLogger().warning(
                        "Put back " + missing.size() + " player(s) that were "
                        + "missing from the shared database."
                );
            }
        }

        return updated;
    }

    private String statusText() {
        SyncStore current = store;

        return SyncStatus.format(
                current == null ? null : current.type(),
                lastSuccessfulSync.get(),
                System.currentTimeMillis(),
                intervalSeconds,
                lastError
        );
    }

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        if (!command.getName().equalsIgnoreCase("whitelistsync")) {
            return false;
        }

        if (!sender.hasPermission("whitelistsync.admin")) {
            sender.sendMessage(
                    "You do not have permission to use this command."
            );
            return true;
        }

        String subcommand = args.length == 0
                ? "status"
                : args[0].toLowerCase(Locale.ROOT);

        switch (subcommand) {
            case "status" ->
                sender.sendMessage(
                        "WhitelistSync: " + statusText()
                );

            case "sync" -> {
                if (cycleRunning.get()) {
                    sender.sendMessage(
                            "WhitelistSync: sync already running."
                    );
                } else {
                    Bukkit.getScheduler().runTask(
                            this,
                            this::beginSync
                    );
                    sender.sendMessage("WhitelistSync: sync queued.");
                }
            }

            case "reload" -> {
                if (cycleRunning.get()) {
                    sender.sendMessage(
                            "WhitelistSync: wait for the current sync "
                            + "to finish before reloading."
                    );
                    return true;
                }

                // Before anything is reset: with an unreadable file the current
                // settings, database and baseline all stay in use.
                String problem = ConfigFile.problem(configFile());

                if (problem != null) {
                    sender.sendMessage(
                            "WhitelistSync: " + problem
                            + ". Nothing was reloaded; the current settings "
                            + "stay in use."
                    );
                    return true;
                }

                // The baseline stays, so edits made since the last cycle are
                // still published; a new database is seeded with whatever it
                // lacks.
                reloadConfig();
                loadSettings();
                firstSync = true;
                connectStore();
                startPolling();

                sender.sendMessage(
                        "WhitelistSync: configuration reloaded; "
                        + "database configuration valid: "
                        + (store != null)
                        + (store == null && lastError != null
                                ? " (" + lastError + ")"
                                : "")
                );
            }

            default ->
                sender.sendMessage(
                        "Usage: /whitelistsync <sync|status|reload>"
                );
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        return args.length == 1
                ? StringUtil.copyPartialMatches(
                        args[0],
                        List.of("sync", "status", "reload"),
                        new ArrayList<>()
                )
                : List.of();
    }
}
