package de.voicecrack.voiceNationCore;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import de.voicecrack.voiceNationCore.commands.CoreCommand;
import de.voicecrack.voiceNationCore.commands.CoreAdminCommand;
import de.voicecrack.voiceNationCore.commands.RejoinCommand;
import de.voicecrack.voiceNationCore.managers.AuditLogDispatcher;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.config.BadgesConfig;
import de.voicecrack.voiceNationCore.database.Database;
import de.voicecrack.voiceNationCore.integrations.TabPlaceholderHook;
import de.voicecrack.voiceNationCore.listeners.CoreListener;
import de.voicecrack.voiceNationCore.managers.ChatBufferManager;
import de.voicecrack.voiceNationCore.managers.FriendManager;
import de.voicecrack.voiceNationCore.managers.ManhuntRouter;
import de.voicecrack.voiceNationCore.managers.PartyManager;
import de.voicecrack.voiceNationCore.managers.PunishmentManager;
import de.voicecrack.voiceNationCore.managers.ReportManager;
import de.voicecrack.voiceNationCore.managers.SessionTracker;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Plugin(
        id = "voicenation-core",
        name = "VoiceNation-Core",
        version = "1.14.1",
        dependencies = {
                @Dependency(id = "luckperms", optional = true),
                @Dependency(id = "floodgate", optional = true),
                @Dependency(id = "carbonchat", optional = true),
                @Dependency(id = "tab", optional = true)
        }
)
public class VoiceNationCore {

    public static final MinecraftChannelIdentifier CHANNEL =
            MinecraftChannelIdentifier.from("voicenation:main");

    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDirectory;
    private Database database;
    private PluginConfig config;
    private volatile BadgesConfig badgesConfig;
    private FriendManager friendManager;
    private PartyManager partyManager;
    private ManhuntRouter manhuntRouter;
    private PunishmentManager punishmentManager;
    private ReportManager reportManager;
    private TabPlaceholderHook tabPlaceholderHook;
    private PluginMessageBridge bridge;
    private SessionTracker sessionTracker;
    private ScheduledTask manhuntHealthTask;
    private ScheduledTask reconnectCleanupTask;
    private final ConcurrentMap<UUID, RejoinCommand.ReconnectSession> reconnectSessions =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, ReconnectForfeit> reconnectForfeits = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> manhuntMatchStates = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, String> manhuntRoleOrders = new ConcurrentHashMap<>();
    private final AtomicBoolean partyRankWarningLogged = new AtomicBoolean();
    private static volatile de.voicecrack.voiceNationCore.api.VoiceNationCoreAPI api;

    @Inject
    public VoiceNationCore(ProxyServer server, Logger logger, @com.velocitypowered.api.plugin.annotation.DataDirectory Path dataDirectory) {
        this.server = server;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialization(ProxyInitializeEvent event) {
        try {
            config = PluginConfig.load(dataDirectory);
            badgesConfig = BadgesConfig.load(dataDirectory);
            database = new Database(config);
            database.initializeSchema().whenComplete((ignored, error) -> {
                if (error != null) {
                    logger.error("Unable to initialize the VoiceNation database schema.", error);
                } else {
                    logger.info("VoiceNation database schema is ready.");
                }
            });
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to initialize VoiceNation-Core.", exception);
        }

        ChatBufferManager chatBuffer = new ChatBufferManager();
        bridge = new PluginMessageBridge(CHANNEL);
        friendManager = new FriendManager(server, database);
        partyManager = new PartyManager(server, bridge, config, this::partyChatRankPrefix);
        manhuntRouter = new ManhuntRouter(server, partyManager, logger);
        manhuntRouter.refreshServerHealth();
        manhuntHealthTask = server.getScheduler().buildTask(this, manhuntRouter::refreshServerHealth)
                .repeat(5, java.util.concurrent.TimeUnit.SECONDS).schedule();
        reconnectCleanupTask = server.getScheduler().buildTask(this, this::expireReconnectSessions)
                .repeat(1, java.util.concurrent.TimeUnit.SECONDS).schedule();
        initializeTabPlaceholderHook();
        AuditLogDispatcher auditLogs = new AuditLogDispatcher(logger);
        punishmentManager = new PunishmentManager(server, database, config, logger, auditLogs);
        reportManager = new ReportManager(server, database, config, bridge, chatBuffer, punishmentManager, logger, auditLogs);
        api = new de.voicecrack.voiceNationCore.api.VoiceNationCoreAPI(
                friendManager, partyManager, punishmentManager, reportManager, auditLogs
        );
        sessionTracker = new SessionTracker(server, database, bridge, api, logger);

        server.getChannelRegistrar().register(CHANNEL);
        server.getEventManager().register(this, new CoreListener(
                server, database, config, bridge, friendManager, partyManager,
                punishmentManager, reportManager, chatBuffer, sessionTracker, logger,
                this::updateManhuntMatchState, reconnectSessions, this::forfeitReconnectSession,
                manhuntRouter, this::updateManhuntRoleOrder
        ));
        CoreCommand command = new CoreCommand(server, config, friendManager, partyManager, punishmentManager,
                reportManager, bridge, sessionTracker, this::forfeitReconnectSession);
        server.getCommandManager().register("friend", command, "f");
        server.getCommandManager().register("party", command, "p");
        server.getCommandManager().register("hub", command);
        server.getCommandManager().register("lobby", command, "l");
        server.getCommandManager().register("leave", command);
        server.getCommandManager().register("rejoin", new RejoinCommand(server, reconnectSessions), "reconnect");
        server.getCommandManager().register("punish", command);
        server.getCommandManager().register("checkpunish", command);
        server.getCommandManager().register("unpunish", command);
        server.getCommandManager().register("ban", command);
        server.getCommandManager().register("mute", command);
        server.getCommandManager().register("kick", command);
        server.getCommandManager().register("warn", command);
        server.getCommandManager().register("report", command);
        server.getCommandManager().register("reports", command);
        server.getCommandManager().register("reportreview", command);
        server.getCommandManager().register("reportdeny", command);
        server.getCommandManager().register("reportaccept", command);
        server.getCommandManager().register("playtime", command);
        server.getCommandManager().register("alts", command);
        server.getCommandManager().register("sessions", command);
        server.getCommandManager().register("punishments", command);
        server.getCommandManager().register("adminspectate", command);
        server.getCommandManager().register("vncore", new CoreAdminCommand(this));
        logger.info("VoiceNation-Core initialized.");
    }

    @Subscribe
    public void onShutdown(com.velocitypowered.api.event.proxy.ProxyShutdownEvent event) {
        if (manhuntHealthTask != null) {
            manhuntHealthTask.cancel();
            manhuntHealthTask = null;
        }
        if (reconnectCleanupTask != null) {
            reconnectCleanupTask.cancel();
            reconnectCleanupTask = null;
        }
        if (tabPlaceholderHook != null) {
            server.getEventManager().unregisterListener(this, tabPlaceholderHook);
            tabPlaceholderHook.close();
            tabPlaceholderHook = null;
        }
        if (sessionTracker != null) {
            try {
                sessionTracker.finishAll(server.getAllPlayers()).get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception exception) {
                logger.error("Could not save all active player sessions during proxy shutdown.", exception);
            }
        }
        if (database != null) {
            database.close();
        }
        server.getChannelRegistrar().unregister(CHANNEL);
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        updateManhuntRoleOrder(event.getPlayer().getUniqueId(), "0");
        expireReconnectSessions();
        event.getPlayer().getCurrentServer().ifPresent(connection -> {
            String serverName = connection.getServer().getServerInfo().getName();
            rememberReconnect(event.getPlayer().getUniqueId(), serverName, System.currentTimeMillis());
        });
        if (sessionTracker != null) {
            sessionTracker.finish(event.getPlayer().getUniqueId());
        }
        if (partyManager != null) {
            partyManager.leaveOnDisconnect(event.getPlayer().getUniqueId(), event.getPlayer().getUsername());
        }
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        String connectedServer = event.getPlayer().getCurrentServer()
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        RegisteredServer previous = event.getPreviousServer();
        if (previous != null) {
            String previousServer = previous.getServerInfo().getName();
            if (RejoinCommand.isManhuntServer(previousServer)
                    && !RejoinCommand.isManhuntServer(connectedServer)) {
                rememberReconnect(event.getPlayer().getUniqueId(), previousServer, System.currentTimeMillis());
            } else if (RejoinCommand.isManhuntServer(previousServer)
                    && !previousServer.equalsIgnoreCase(connectedServer)) {
                consumeReconnectForfeit(event.getPlayer().getUniqueId(), previousServer,
                        System.currentTimeMillis());
            }
        }
        reconnectSessions.computeIfPresent(event.getPlayer().getUniqueId(), (uuid, session) ->
                session.serverName().equalsIgnoreCase(connectedServer) ? null : session);
    }

    private void updateManhuntMatchState(String serverName, String state) {
        String normalizedServer = serverName.toLowerCase(Locale.ROOT);
        String normalizedState = state.toUpperCase(Locale.ROOT);
        manhuntMatchStates.put(normalizedServer, normalizedState);
        if (normalizedState.equals("WAITING") || normalizedState.equals("ENDING")) {
            reconnectSessions.entrySet().removeIf(entry ->
                    entry.getValue().serverName().equalsIgnoreCase(serverName));
            reconnectForfeits.entrySet().removeIf(entry ->
                    entry.getValue().serverName().equalsIgnoreCase(serverName));
        }
    }

    private void expireReconnectSessions() {
        long now = System.currentTimeMillis();
        reconnectSessions.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
        reconnectForfeits.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
    }

    private void rememberReconnect(UUID playerId, String serverName, long now) {
        if (!RejoinCommand.isManhuntServer(serverName)) return;
        if (consumeReconnectForfeit(playerId, serverName, now)) return;
        String matchState = manhuntMatchStates.get(serverName.toLowerCase(Locale.ROOT));
        if (matchState == null || !(matchState.equals("WAITING_FOR_RUNNER")
                || matchState.equals("HEADSTART") || matchState.equals("INGAME")
                || matchState.equals("PAUSED"))) {
            return;
        }
        reconnectSessions.put(playerId,
                new RejoinCommand.ReconnectSession(serverName, now + 60_000L));
    }

    private void forfeitReconnectSession(UUID playerId, String serverName) {
        reconnectSessions.remove(playerId);
        String currentServer = server.getPlayer(playerId)
                .flatMap(player -> player.getCurrentServer())
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse("");
        if (!serverName.equalsIgnoreCase(currentServer)) {
            reconnectForfeits.remove(playerId);
            return;
        }
        reconnectForfeits.put(playerId,
                new ReconnectForfeit(serverName, System.currentTimeMillis() + 30_000L));
    }

    private boolean consumeReconnectForfeit(UUID playerId, String serverName, long now) {
        ReconnectForfeit forfeit = reconnectForfeits.get(playerId);
        if (forfeit == null) return false;
        if (forfeit.expiresAtMillis() <= now) {
            reconnectForfeits.remove(playerId, forfeit);
            return false;
        }
        if (!forfeit.serverName().equalsIgnoreCase(serverName)) return false;
        reconnectForfeits.remove(playerId, forfeit);
        reconnectSessions.remove(playerId);
        return true;
    }

    private record ReconnectForfeit(String serverName, long expiresAtMillis) { }

    private String partyChatRankPrefix(Player player) {
        BadgesConfig current = badgesConfig;
        if (current == null) return "<gray>[PLAYER]</gray> ";
        String primaryGroup = "";
        if (server.getPluginManager().getPlugin("luckperms").isPresent()) {
            try {
                User user = LuckPermsProvider.get().getUserManager().getUser(player.getUniqueId());
                if (user != null) primaryGroup = user.getPrimaryGroup().toLowerCase(Locale.ROOT);
            } catch (RuntimeException | LinkageError exception) {
                if (partyRankWarningLogged.compareAndSet(false, true)) {
                    logger.warn("LuckPerms is present but party-chat rank groups could not be read.", exception);
                }
            }
        }

        BadgesConfig.Rank matched = null;
        for (BadgesConfig.Rank rank : current.ranks()) {
            if (rank.id().equals("PLAYER")) continue;
            if (rank.groups().contains(primaryGroup)
                    || (!rank.permission().isBlank() && player.hasPermission(rank.permission()))) {
                matched = rank;
                break;
            }
        }
        if (matched == null) {
            matched = current.ranks().stream().filter(rank -> rank.id().equals("PLAYER"))
                    .findFirst().orElse(null);
        }
        if (matched == null) return "<gray>[PLAYER]</gray> ";
        if (current.enabled() && !matched.glyph().isBlank()) {
            return current.formattedGlyph(matched.glyph()) + " ";
        }
        return "<" + matched.color() + ">[" + Text.escape(matched.id()) + "]</"
                + matched.color() + "> ";
    }

    private void initializeTabPlaceholderHook() {
        if (server.getPluginManager().getPlugin("tab").isEmpty()) {
            return;
        }
        TabPlaceholderHook hook = new TabPlaceholderHook(this, server, friendManager, partyManager, logger,
                badgesConfig, manhuntRoleOrders);
        try {
            hook.register();
            server.getEventManager().register(this, hook);
            tabPlaceholderHook = hook;
            logger.info("TAB placeholder integration initialized.");
        } catch (Exception | LinkageError exception) {
            try {
                server.getEventManager().unregisterListener(this, hook);
            } catch (RuntimeException | LinkageError unregisterError) {
                logger.warn("Could not unregister the partially initialized TAB listener.", unregisterError);
            }

            hook.close();
            logger.warn("TAB is present but its placeholder integration could not be initialized; continuing without it.",
                    exception);
        }
    }

    public boolean reloadBadges() {
        try {
            BadgesConfig reloaded = BadgesConfig.load(dataDirectory);
            badgesConfig = reloaded;
            if (tabPlaceholderHook != null) tabPlaceholderHook.reloadBadges(reloaded);
            logger.info("VoiceNation badge and scoreboard icon settings reloaded.");
            return true;
        } catch (Exception exception) {
            logger.error("Unable to reload VoiceNation badges.yml.", exception);
            return false;
        }
    }

    private void updateManhuntRoleOrder(UUID playerId, String roleOrder) {
        if ("1".equals(roleOrder) || "2".equals(roleOrder) || "3".equals(roleOrder)) {
            manhuntRoleOrders.put(playerId, roleOrder);
        } else {
            manhuntRoleOrders.remove(playerId);
        }
        if (tabPlaceholderHook != null) tabPlaceholderHook.refreshPlayer(playerId);
    }

    public static de.voicecrack.voiceNationCore.api.VoiceNationCoreAPI getApi() {
        return api;
    }

}
