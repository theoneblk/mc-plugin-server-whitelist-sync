package dev.example.whitelistsync;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.command.MessageTarget;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.entity.OfflinePlayerMock;

import dev.example.sync.store.StoreRegistry;
import dev.example.sync.store.StoreSettings;
import dev.example.sync.store.SyncEntry;
import dev.example.sync.store.SyncStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Runs the whole plugin against a real H2 database on a simulated server.
 * {@link #other} plays the part of another server sharing that database.
 */
class PluginOnServerTest {

    private static final UUID ALICE = new UUID(0L, 1L);
    private static final UUID BOB = new UUID(0L, 2L);
    private static final UUID MARKER = new UUID(0L, 3L);

    @TempDir
    Path directory;

    private ServerMock server;
    private WhitelistSyncPlugin plugin;
    private SyncStore other;
    private String file;

    @BeforeEach
    void start() throws Exception {
        server = MockBukkit.mock(new ServerWithWhitelist());
        file = directory.resolve("shared").toString();
        other = StoreRegistry.withDefaults().create(
                StoreSettings.fromFlat(Map.of(
                        "database-type", "h2",
                        "h2.file", file,
                        "h2.table", "shared_whitelist"
                )),
                WhitelistSchema.SCHEMA
        );
        other.initialize();
    }

    @AfterEach
    void stop() {
        MockBukkit.unmock();
        other.close();
    }

    @Test
    void startupMergesLocalAndSharedEntries() throws Exception {
        add(ALICE);
        publishFromOther(BOB, true);

        load();

        await("both sides to have both entries", () -> has(BOB)
                && shared(ALICE));
        assertTrue(has(ALICE));
    }

    @Test
    void removalOnAnotherServerIsAppliedHere() throws Exception {
        loadWithAliceShared();

        publishFromOther(ALICE, false);

        await("the removal to arrive", () -> !has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void playersRemovedOnAnotherServerAreKicked() throws Exception {
        load();
        PlayerMock removed = join();
        PlayerMock bystander = join();
        PlayerMock operator = join();
        operator.setOp(true);
        PlayerMock bypasser = join();
        bypasser.addAttachment(plugin, "whitelist.bypass", true);
        server.setWhitelist(true);

        removeFromOther(operator, bypasser, removed);

        assertFalse(removed.isOnline());
        assertTrue(bystander.isOnline());
        assertTrue(operator.isOnline());
        assertTrue(bypasser.isOnline());
    }

    @Test
    void removedPlayersStayWhenTheWhitelistOrKickingIsOff() throws Exception {
        load();
        PlayerMock first = join();
        PlayerMock second = join();

        removeFromOther(first);
        assertTrue(first.isOnline());

        server.setWhitelist(true);
        plugin.getConfig().set("kick-removed-players", false);
        plugin.saveConfig();
        reload(server.getConsoleSender());
        removeFromOther(second);
        assertTrue(second.isOnline());
    }

    /** A whitelisted player who is online. MockBukkit needs the whitelist off. */
    private PlayerMock join() {
        PlayerMock player = new PlayerMock(server,
                "online" + server.getOnlinePlayers().size(), UUID.randomUUID());
        add(player.getUniqueId());
        server.addPlayer(player);
        assertTrue(player.isOnline());
        return player;
    }

    /** Returns once this server has applied the removals. */
    private void removeFromOther(PlayerMock... players) throws Exception {
        for (PlayerMock player : players) {
            await("the player to be shared", () -> shared(player.getUniqueId()));
        }
        syncOnce();
        for (PlayerMock player : players) {
            publishFromOther(player.getUniqueId(), false);
        }
        for (PlayerMock player : players) {
            await("the removal to arrive", () -> !has(player.getUniqueId()));
        }
        syncOnce();
    }

    @Test
    void droppedTableIsRefilledInsteadOfClearingThisServer() throws Exception {
        loadWithAliceShared();

        sql("DROP TABLE \"shared_whitelist\"");

        await("the shared entry to be restored", () -> shared(ALICE));
        syncOnce();
        assertTrue(has(ALICE));
    }

    /** No query fails here, so nothing but the missing row shows the loss. */
    @Test
    void emptiedTableIsRefilledInsteadOfClearingThisServer() throws Exception {
        loadWithAliceShared();

        sql("DELETE FROM \"shared_whitelist\"");

        await("the shared entry to be restored", () -> shared(ALICE));
        syncOnce();
        assertTrue(has(ALICE));
    }

    @Test
    void removalMadeHereIsPublishedToAnEmptiedTable() throws Exception {
        loadWithAliceShared();

        remove(ALICE);
        sql("DELETE FROM \"shared_whitelist\"");
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void reloadKeepsLocalEntriesWhenTheDatabaseIsNew() throws Exception {
        loadWithAliceShared();
        reload(server.getConsoleSender());
        // No cycle starts until the next tick, so the first one sees this.
        sql("DELETE FROM \"shared_whitelist\"");

        await("the entry to be seeded", () -> shared(ALICE));
        assertTrue(has(ALICE));
    }

    @Test
    void unusableDatabaseLeavesLocalEntriesAlone() throws Exception {
        add(ALICE);
        load("no-such-database");

        server.getScheduler().performTicks(200);
        assertTrue(has(ALICE));
        assertFalse(shared(ALICE));

        plugin.getConfig().set("database-type", "h2");
        plugin.saveConfig();
        reload(server.getConsoleSender());
        await("syncing to recover", () -> shared(ALICE));
    }

    @Test
    void changesMadeJustBeforeShutdownArePublished() throws Exception {
        loadWithAliceShared();

        remove(ALICE);
        add(BOB);
        server.getPluginManager().disablePlugin(plugin);

        assertFalse(shared(ALICE));
        assertTrue(shared(BOB));
    }

    /**
     * Bukkit reads a file with a syntax error as the defaults, and saving a
     * generated server ID would then write those over the file.
     */
    @Test
    void reloadWithAnInvalidConfigChangesNothing() throws Exception {
        loadWithAliceShared();
        reload(server.getConsoleSender()); // leaves no cycle running
        String broken = breakConfig();
        PlayerMock admin = server.addPlayer();
        admin.setOp(true);

        // Made before the reload: published only if the baseline is kept.
        remove(ALICE);
        String reply = reload(admin);

        assertTrue(reply.contains("not valid YAML, see line"), reply);
        assertFalse(reply.contains("top-secret"), reply);
        assertEquals(broken, Files.readString(configFile()));

        syncOnce(); // still the same database
        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void startupWithAnInvalidConfigDisablesThePlugin() throws Exception {
        load();
        server.getPluginManager().disablePlugin(plugin);
        String broken = breakConfig();

        server.getPluginManager().enablePlugin(plugin);

        assertFalse(plugin.isEnabled());
        assertEquals(broken, Files.readString(configFile()));
        assertFalse(Files.exists(
                plugin.getDataFolder().toPath().resolve("data/whitelistsync.mv.db")));
    }

    @Test
    void failedConnectionIsRetriedWithoutAReloadAndLoggedOnce()
            throws Exception {
        Path obstacle = directory.resolve("obstacle");
        Files.createFile(obstacle);
        file = obstacle.resolve("shared").toString();
        add(ALICE);
        load();

        List<LogRecord> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().addHandler(new Handler() {
            @Override
            public void publish(LogRecord entry) {
                if (entry.getLevel().intValue() >= Level.WARNING.intValue()) {
                    logged.add(entry);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        for (int i = 0; i < 20; i++) {
            server.getScheduler().performTicks(100);
            Thread.sleep(5);
        }

        assertEquals(List.of(), logged); // the reload has already logged it

        Files.delete(obstacle);
        await("the retry to create the database", () -> Files.exists(
                obstacle.resolve("shared.mv.db")));
        assertTrue(has(ALICE));
    }

    /** The cycle publishes a removal but cannot read the table back. */
    @Test
    void changeIsPublishedOnceWhenTheRestOfTheCycleFails() throws Exception {
        loadWithAliceShared();
        sql("ALTER TABLE \"shared_whitelist\" ALTER COLUMN \"username\" RENAME TO \"x\"");

        remove(ALICE);
        await("the removal to be published", () -> !activeRow(ALICE));

        sql("ALTER TABLE \"shared_whitelist\" ALTER COLUMN \"x\" RENAME TO \"username\"");
        publishFromOther(ALICE, true); // newer than the removal made here
        syncOnce();

        assertTrue(shared(ALICE));
        assertTrue(has(ALICE));
    }

    /** For example while the database was down when the server started. */
    @Test
    void changesMadeBeforeTheFirstSyncArePublished() throws Exception {
        publishFromOther(ALICE, true);
        publishFromOther(BOB, false);
        add(ALICE);
        load();

        remove(ALICE);
        add(BOB);
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
        assertTrue(has(BOB));
        assertTrue(shared(BOB));
    }

    @Test
    void changesMadeJustBeforeAReloadArePublished() throws Exception {
        loadWithAliceShared();

        reload(server.getConsoleSender());
        // No cycle runs now, so only the second reload can publish this.
        remove(ALICE);
        reload(server.getConsoleSender());
        syncOnce();

        assertFalse(has(ALICE));
        assertFalse(shared(ALICE));
    }

    @Test
    void changesLostAtShutdownAreNamedInTheLog() throws Exception {
        add(ALICE);
        load("no-such-database");
        List<String> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(LogRecord entry) {
                logged.add(entry.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        remove(ALICE);
        server.getPluginManager().disablePlugin(plugin);

        assertTrue(logged.stream().anyMatch(m -> m.contains(key(ALICE))),
                logged.toString());
    }

    @Test
    void unusableRowIsReportedOnce() throws Exception {
        load();
        List<String> logged = new CopyOnWriteArrayList<>();
        plugin.getLogger().setFilter(entry -> {
            logged.add(entry.getMessage());
            return true;
        });
        other.publish("not-a-uuid", Map.of(), true, "other", "test");
        syncOnce();
        syncOnce();

        assertEquals(1, logged.stream()
                .filter(m -> m.contains("not-a-uuid")).count(),
                logged.toString());
    }

    private Path configFile() {
        return plugin.getDataFolder().toPath().resolve("config.yml");
    }

    /** Leaves a quote unclosed on a line that holds a password. */
    private String breakConfig() throws Exception {
        String broken = "server-id: \"\"\nmariadb:\n"
                + "  password: \"top-secret\n  table: x\n";
        Files.writeString(configFile(), broken);

        return broken;
    }

    private void loadWithAliceShared() throws Exception {
        add(ALICE);
        load();
        await("the local entry to be shared", () -> shared(ALICE));
        syncOnce();
    }

    private void load() {
        load("h2");
    }

    private void load(String type) {
        plugin = MockBukkit.load(WhitelistSyncPlugin.class);
        // Nothing has synced yet: the first cycle waits for the scheduler.
        plugin.getConfig().set("database-type", type);
        plugin.getConfig().set("h2.file", file);
        plugin.saveConfig();
        server.dispatchCommand(server.getConsoleSender(), "whitelistsync reload");
    }

    /** Waits until a change published by the other server has arrived. */
    private void syncOnce() throws Exception {
        publishFromOther(MARKER, true);
        await("the marker to arrive", () -> has(MARKER));
        publishFromOther(MARKER, false);
        await("the marker to go", () -> !has(MARKER));
    }

    /**
     * Reloads and returns the reply. A reload is refused while a cycle is
     * running, so it is repeated until that cycle has finished.
     */
    private <T extends CommandSender & MessageTarget> String reload(T sender)
            throws Exception {
        String[] reply = new String[1];

        await("the reload to be accepted", () -> {
            while (sender.nextMessage() != null) {
                // drop replies to earlier commands
            }

            server.dispatchCommand(sender, "whitelistsync reload");
            reply[0] = sender.nextMessage();
            return !reply[0].contains("wait for the current sync");
        });
        return reply[0];
    }

    private void await(String what, Callable<Boolean> condition)
            throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;

        while (!condition.call()) {
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for " + what);
            }

            server.getScheduler().performTicks(20);
            Thread.sleep(5);
        }
    }

    private void sql(String statement) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + file + ";AUTO_SERVER=TRUE;WRITE_DELAY=0",
                "sa", ""); Statement s = connection.createStatement()) {
            s.execute(statement);
        }
    }

    private boolean activeRow(UUID id) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:file:" + file + ";AUTO_SERVER=TRUE;WRITE_DELAY=0",
                "sa", ""); Statement s = connection.createStatement();
                ResultSet rs = s.executeQuery("SELECT \"active\" FROM \"shared_whitelist\""
                        + " WHERE \"uuid\" = '" + key(id) + "'")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    private boolean shared(UUID id) {
        try {
            List<SyncEntry> active = other.fetchActive(100);
            return active.stream().anyMatch(e -> e.key().equals(key(id)));
        } catch (Exception exception) {
            return false; // the table is missing
        }
    }

    private static String key(UUID id) {
        return id.toString();
    }

    private void publishFromOther(UUID id, boolean active) throws Exception {
        other.publish(key(id), Map.of(), active, "other", "test");
    }

    private void add(UUID id) {
        Bukkit.getOfflinePlayer(id).setWhitelisted(true);
    }

    private void remove(UUID id) {
        Bukkit.getOfflinePlayer(id).setWhitelisted(false);
    }

    private boolean has(UUID id) {
        return Bukkit.getWhitelistedPlayers().stream()
                .map(OfflinePlayer::getUniqueId)
                .anyMatch(id::equals);
    }

    /** MockBukkit whitelists an offline player even when told to remove them. */
    private static final class ServerWithWhitelist extends ServerMock {

        private final Map<UUID, OfflinePlayer> players = new HashMap<>();

        @Override
        public OfflinePlayer getOfflinePlayer(UUID id) {
            return players.computeIfAbsent(id, key -> new OfflinePlayerMock(
                    key, "player" + key.getLeastSignificantBits()) {
                @Override
                public void setWhitelisted(boolean value) {
                    if (value) {
                        getWhitelistedPlayers().add(this);
                    } else {
                        getWhitelistedPlayers().remove(this);
                    }
                }
            });
        }
    }
}
