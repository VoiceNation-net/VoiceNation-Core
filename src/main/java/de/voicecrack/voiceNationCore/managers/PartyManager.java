package de.voicecrack.voiceNationCore.managers;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import de.voicecrack.voiceNationCore.config.PluginConfig;
import de.voicecrack.voiceNationCore.messaging.PluginMessageBridge;
import de.voicecrack.voiceNationCore.util.Text;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

public final class PartyManager {
    public static final int MAX_PARTY_SIZE = 4;

    public static final class Party {
        private final UUID id = UUID.randomUUID();
        private UUID leader;
        private final Set<UUID> members = ConcurrentHashMap.newKeySet();
        private final Set<UUID> invites = ConcurrentHashMap.newKeySet();
        private volatile boolean privateMode;
        private volatile String privateServer;
        private Party(UUID leader) { this.leader = leader; members.add(leader); }
        public UUID id() { return id; }
        public UUID leader() { return leader; }
        public Set<UUID> members() { return Set.copyOf(members); }
        public Set<UUID> membersAndInvites() {
            Set<UUID> participants = ConcurrentHashMap.newKeySet();
            participants.addAll(members);
            participants.addAll(invites);
            return Set.copyOf(participants);
        }
        public boolean privateMode() { return privateMode; }
    }

    private record ManhuntStatus(int queuedPlayers, int maxPlayers, long updatedAtMillis) {}
    private record ManhuntHealth(boolean online, int playerCount, int maxPlayers, long updatedAtMillis) {}

    private final ProxyServer server;
    private final PluginMessageBridge bridge;
    private final PluginConfig config;
    private final Function<Player, String> partyRankPrefix;
    private final Map<UUID, Party> parties = new ConcurrentHashMap<>();
    private final Set<String> privateServers = ConcurrentHashMap.newKeySet();
    private final Map<String, UUID> privatePartyByServer = new ConcurrentHashMap<>();
    private final Map<String, ManhuntStatus> manhuntStatuses = new ConcurrentHashMap<>();
    private final Map<String, ManhuntHealth> manhuntHealth = new ConcurrentHashMap<>();

    public PartyManager(ProxyServer server, PluginMessageBridge bridge, PluginConfig config,
                        Function<Player, String> partyRankPrefix) {
        this.server = server;
        this.bridge = bridge;
        this.config = config;
        this.partyRankPrefix = partyRankPrefix;
    }

    public Optional<Party> party(UUID member) { return Optional.ofNullable(parties.get(member)); }
    public Optional<Party> partyForParticipant(UUID playerId) {
        Party activeParty = parties.get(playerId);
        if (activeParty != null) return Optional.of(activeParty);
        return parties.values().stream().filter(party -> party.invites.contains(playerId)).findFirst();
    }
    public int maxPartySize() { return MAX_PARTY_SIZE; }

    public synchronized Party getOrCreate(UUID leader) {
        Party existing = parties.get(leader);
        return existing != null ? existing : create(leader);
    }
    private Party create(UUID leader) {
        Party party = new Party(leader);
        parties.put(leader, party);
        updatePrivateReservation(party, currentServerName(leader));
        return party;
    }

    public synchronized void invite(UUID inviter, UUID target) {
        Party party = getOrCreate(inviter);
        if (!party.leader.equals(inviter)) throw new IllegalStateException("Only the party leader can invite players.");
        if (partyForParticipant(target).isPresent()) {
            throw new IllegalStateException("That player is already in a party or has another pending invite.");
        }
        if (party.members.size() + party.invites.size() >= MAX_PARTY_SIZE) {
            throw new IllegalStateException("Your party is full.");
        }
        party.invites.add(target);
        if (party.privateServer != null) updatePrivateReservation(party, party.privateServer);
    }

    public synchronized void accept(UUID player, UUID leader) {
        Party party = parties.get(leader);
        if (party == null || !party.invites.remove(player)) throw new IllegalStateException("You do not have a pending party invite from that player.");
        if (parties.containsKey(player)) leave(player);
        party.members.add(player);
        parties.put(player, party);
        if (party.privateServer != null) updatePrivateReservation(party, party.privateServer);
        broadcast(party, "<green>" + Text.escape(server.getPlayer(player).map(Player::getUsername).orElse("A player")) + " joined the party.");
    }

    public synchronized void deny(UUID player, UUID leader) {
        Party party = parties.get(leader);
        if (party == null || !party.invites.remove(player)) throw new IllegalStateException("You do not have a pending party invite from that player.");
        if (party.privateServer != null) updatePrivateReservation(party, party.privateServer);
    }

    public synchronized void kick(UUID leader, UUID target) {
        Party party = requireLeader(leader);
        if (!party.members.remove(target)) throw new IllegalStateException("That player is not in your party.");
        parties.remove(target);
        notify(target, "<red>You were removed from the party.");
        broadcast(party, "<gray>" + Text.escape(name(target)) + " was removed from the party.");
        if (party.privateServer != null) updatePrivateReservation(party, party.privateServer);
    }

    public synchronized void promote(UUID leader, UUID target) {
        Party party = requireLeader(leader);
        if (!party.members.contains(target)) throw new IllegalStateException("That player is not in your party.");
        party.leader = target;
        updatePrivateReservation(party, currentServerName(target));
        broadcast(party, "<green>" + Text.escape(name(target)) + " is now the party leader.");
    }

    public synchronized void leave(UUID player) {
        leave(player, name(player));
    }

    private void leave(UUID player, String playerName) {
        Party party = parties.remove(player);
        if (party == null) throw new IllegalStateException("You are not in a party.");
        party.members.remove(player);
        if (party.members.isEmpty()) {
            releasePrivateServer(party);
            return;
        }
        if (party.leader.equals(player)) {
            UUID next = party.members.iterator().next();
            party.leader = next;
            updatePrivateReservation(party, currentServerName(next));
            broadcast(party, "<gray>The party leader left. " + Text.escape(name(next)) + " is now the leader.");
        } else {
            broadcast(party, "<gray>" + Text.escape(playerName) + " left the party.");
            if (party.privateServer != null) updatePrivateReservation(party, party.privateServer);
        }
    }

    public synchronized void leaveOnDisconnect(UUID player, String playerName) {
        if (parties.containsKey(player)) leave(player, playerName);
    }

    public synchronized void togglePrivate(Player leader) {
        Party party = requireLeader(leader.getUniqueId());
        party.privateMode = !party.privateMode;
        setPrivateServer(party, party.privateMode);
        broadcast(party, party.privateMode ? "<green>Private mode enabled." : "<gray>Private mode disabled.");
    }

    public void chat(Player sender, String message) {
        Party party = parties.get(sender.getUniqueId());
        if (party == null) throw new IllegalStateException("You are not in a party.");
        String formatted = "<#E03CE0>[Party] " + partyRankPrefix.apply(sender)
                + "<#FF55FF>" + Text.escape(sender.getUsername()) + " <dark_gray>┃ <white>"
                + Text.escape(message);
        for (UUID member : party.members()) notify(member, formatted);
    }

    public List<String> list(UUID member) {
        Party party = parties.get(member);
        if (party == null) return List.of();
        return party.members().stream().map(this::name).toList();
    }

    public synchronized void syncLeaderServer(Player leader, RegisteredServer previous, RegisteredServer destination) {
        Party party = parties.get(leader.getUniqueId());
        if (party == null || !party.leader.equals(leader.getUniqueId())) return;
        for (UUID member : party.members()) {
            if (member.equals(leader.getUniqueId())) continue;
            server.getPlayer(member).ifPresent(player ->
                    player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                        if (error != null || result == null || (!result.isSuccessful()
                                && result.getStatus()
                                != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.SERVER_DISCONNECTED)) {
                            player.sendMessage(Text.message("<red>This game mode is currently unavailable or under maintenance."));
                        }
                    }));
        }
        updatePrivateReservation(party, destination.getServerInfo().getName());
    }

    public boolean isPrivateServer(String serverName) {
        return privateServers.contains(normalizeServerName(serverName));
    }

    public boolean isManhuntServerName(String serverName) {
        return isManhuntServer(serverName);
    }

    public synchronized void updateManhuntStatus(String serverName, int queuedPlayers, int maxPlayers) {
        if (!isManhuntServer(serverName) || queuedPlayers < 0 || maxPlayers < 1) return;
        String normalizedServerName = normalizeServerName(serverName);
        long now = System.currentTimeMillis();
        manhuntStatuses.put(normalizedServerName, new ManhuntStatus(queuedPlayers, maxPlayers, now));
        manhuntHealth.put(normalizedServerName, new ManhuntHealth(true, queuedPlayers, maxPlayers, now));
    }

    public void refreshManhuntServerHealth() {
        for (RegisteredServer registeredServer : server.getAllServers()) {
            String serverName = registeredServer.getServerInfo().getName();
            if (!isManhuntServer(serverName)) continue;
            String normalizedServerName = normalizeServerName(serverName);
            registeredServer.ping().orTimeout(1, java.util.concurrent.TimeUnit.SECONDS)
                    .whenComplete((ping, error) -> {
                        boolean online = error == null && ping != null;
                        int onlinePlayers = online
                                ? ping.getPlayers().map(com.velocitypowered.api.proxy.server.ServerPing.Players::getOnline)
                                        .orElse(0)
                                : 0;
                        int maxPlayers = online
                                ? ping.getPlayers().map(com.velocitypowered.api.proxy.server.ServerPing.Players::getMax)
                                        .orElse(16)
                                : 16;
                        manhuntHealth.put(normalizedServerName, new ManhuntHealth(online, onlinePlayers,
                                Math.max(1, maxPlayers), System.currentTimeMillis()));
                    });
        }
    }

    public synchronized Optional<RegisteredServer> resolveManhuntDestination(Player player,
                                                                               RegisteredServer requested) {
        Party party = partyForParticipant(player.getUniqueId()).orElse(null);
        String currentServer = currentServerName(player.getUniqueId());
        if (requested != null && isManhuntServer(requested.getServerInfo().getName())
                && hasCapacity(requested, party, player)) {
            return Optional.of(requested);
        }

        String reservedServer = party == null ? null : party.privateServer;
        if (reservedServer != null && !reservedServer.equalsIgnoreCase(currentServer)) {
            RegisteredServer reserved = server.getServer(reservedServer).orElse(null);
            if (reserved != null && hasCapacity(reserved, party, player)) {
                return Optional.of(reserved);
            }
        }

        return server.getAllServers().stream()
                .filter(candidate -> isManhuntServer(candidate.getServerInfo().getName()))
                .filter(candidate -> currentServer == null
                        || !candidate.getServerInfo().getName().equalsIgnoreCase(currentServer))
                .filter(candidate -> hasCapacity(candidate, party, player))
                .min(Comparator.comparingDouble(this::loadRatio)
                        .thenComparing(candidate -> normalizeServerName(candidate.getServerInfo().getName())));
    }

    public void connectToManhunt(Player player) {
        Optional<RegisteredServer> destination = resolveManhuntDestination(player, null);
        if (destination.isEmpty()) {
            player.sendMessage(Text.message(
                    "<red>All Manhunt servers are currently full or in a match. Please try again in a moment!</red>"));
            connectToLobby(player);
            return;
        }
        connect(player, destination.get());
    }

    public synchronized void onServerChanged(Player player, RegisteredServer previous, RegisteredServer destination) {
        if (parties.get(player.getUniqueId()) != null && parties.get(player.getUniqueId()).leader.equals(player.getUniqueId())) {
            syncLeaderServer(player, previous, destination);
        }
    }

    private Party requireLeader(UUID id) {
        Party party = parties.get(id);
        if (party == null || !party.leader.equals(id)) throw new IllegalStateException("Only a party leader can do that.");
        return party;
    }

    private void setPrivateServer(Party party, boolean enabled) {
        String currentServer = currentServerName(party.leader);
        if (currentServer != null) {
            if (!enabled && !party.members.isEmpty() && isManhuntServer(currentServer)) {
                updatePrivateReservation(party, currentServer);
            } else if (enabled) {
                updatePrivateReservation(party, currentServer);
            } else {
                releasePrivateServer(party);
            }
        } else if (!enabled && party.members.isEmpty()) {
            releasePrivateServer(party);
        }
    }

    private void updatePrivateReservation(Party party, String serverName) {
        if (party.members.isEmpty() || serverName == null
                || (!party.privateMode && !isManhuntServer(serverName))) {
            releasePrivateServer(party);
            return;
        }
        if (party.privateServer != null && !party.privateServer.equalsIgnoreCase(serverName)) {
            releasePrivateServer(party);
        }
        RegisteredServer destination = server.getServer(serverName).orElse(null);
        if (destination == null) return;
        party.privateServer = serverName;
        String normalizedServerName = normalizeServerName(serverName);
        privateServers.add(normalizedServerName);
        privatePartyByServer.put(normalizedServerName, party.id);
        bridge.send(destination, "PARTY_RESERVE_PRIVATE",
                "true", party.id.toString(), party.leader.toString(),
                party.membersAndInvites().stream().map(UUID::toString)
                        .sorted().collect(java.util.stream.Collectors.joining(",")));
    }

    private void releasePrivateServer(Party party) {
        String reservedServer = party.privateServer;
        if (reservedServer == null) return;
        server.getServer(reservedServer).ifPresent(old -> bridge.send(old, "PARTY_RESERVE_PRIVATE",
                "false", party.id.toString(), party.leader.toString()));
        String normalizedServerName = normalizeServerName(reservedServer);
        privateServers.remove(normalizedServerName);
        privatePartyByServer.remove(normalizedServerName, party.id);
        party.privateServer = null;
    }

    private String currentServerName(UUID playerId) {
        return server.getPlayer(playerId).flatMap(Player::getCurrentServer)
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse(null);
    }

    private boolean isManhuntServer(String serverName) {
        return serverName != null && serverName.regionMatches(true, 0, "manhunt-", 0, 8);
    }

    private boolean hasCapacity(RegisteredServer destination, Party party, Player player) {
        String serverName = normalizeServerName(destination.getServerInfo().getName());
        UUID reservedPartyId = privatePartyByServer.get(serverName);
        if (reservedPartyId != null) {
            Party reservation = findParty(reservedPartyId);
            boolean partyParticipant = reservation != null
                    && (reservation.members.contains(player.getUniqueId())
                    || reservation.invites.contains(player.getUniqueId()));
            if (!partyParticipant && !player.hasPermission("voicenation.manhunt.admin")) return false;
        }

        ManhuntStatus status = manhuntStatuses.get(serverName);
        ManhuntHealth health = manhuntHealth.get(serverName);
        long now = System.currentTimeMillis();
        if (health != null && (!health.online() || now - health.updatedAtMillis() > 90_000L)) return false;
        boolean freshStatus = status != null && now - status.updatedAtMillis() <= 120_000L;
        int maxPlayers = freshStatus ? status.maxPlayers() : health == null ? 16 : health.maxPlayers();
        int queuedPlayers = freshStatus ? status.queuedPlayers() : health == null ? 0 : health.playerCount();
        queuedPlayers = Math.max(queuedPlayers, destination.getPlayersConnected().size());

        int requiredSlots = 1;
        if (party != null && party.leader.equals(player.getUniqueId())) {
            requiredSlots = (int) party.members.stream()
                    .filter(memberId -> server.getPlayer(memberId).isPresent())
                    .filter(memberId -> server.getPlayer(memberId).flatMap(Player::getCurrentServer)
                            .map(connection -> !connection.getServer().getServerInfo().getName()
                                    .equalsIgnoreCase(serverName)).orElse(true))
                    .count();
            if (requiredSlots == 0) requiredSlots = 1;
        }
        return queuedPlayers + requiredSlots <= maxPlayers;
    }

    private double loadRatio(RegisteredServer destination) {
        String serverName = normalizeServerName(destination.getServerInfo().getName());
        ManhuntStatus status = manhuntStatuses.get(serverName);
        ManhuntHealth health = manhuntHealth.get(serverName);
        boolean freshStatus = status != null && System.currentTimeMillis() - status.updatedAtMillis() <= 120_000L;
        int maxPlayers = freshStatus ? status.maxPlayers() : health == null ? 16 : health.maxPlayers();
        int playerCount = Math.max(freshStatus ? status.queuedPlayers() : health == null ? 0 : health.playerCount(),
                destination.getPlayersConnected().size());
        return playerCount / (double) Math.max(1, maxPlayers);
    }

    private Party findParty(UUID partyId) {
        return parties.values().stream().filter(party -> party.id.equals(partyId)).findFirst().orElse(null);
    }

    private void connect(Player player, RegisteredServer destination) {
        if (player.getCurrentServer().map(connection -> connection.getServer().equals(destination)).orElse(false)) {
            return;
        }
        player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
            if (error != null || result == null || (!result.isSuccessful()
                    && result.getStatus()
                    != com.velocitypowered.api.proxy.ConnectionRequestBuilder.Status.SERVER_DISCONNECTED)) {
                player.sendMessage(Text.message("<red>This game mode is currently unavailable or under maintenance.</red>"));
            }
        });
    }

    private void connectToLobby(Player player) {
        server.getServer(config.lobbyServer()).ifPresentOrElse(lobby -> connect(player, lobby),
                () -> player.sendMessage(Text.message("<red>The network lobby is currently unavailable.</red>")));
    }

    private String normalizeServerName(String serverName) {
        return serverName == null ? "" : serverName.toLowerCase(Locale.ROOT);
    }

    private void broadcast(Party party, String message) {
        for (UUID member : party.members()) notify(member, message);
    }

    private void notify(UUID player, String message) {
        server.getPlayer(player).ifPresent(target -> target.sendMessage(Text.message(message)));
    }

    private String name(UUID player) {
        return server.getPlayer(player).map(Player::getUsername).orElse(player.toString());
    }
}
