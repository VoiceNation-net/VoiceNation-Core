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
import java.util.concurrent.ConcurrentHashMap;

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
        public UUID leader() { return leader; }
        public Set<UUID> members() { return Set.copyOf(members); }
        public boolean privateMode() { return privateMode; }
    }

    private final ProxyServer server;
    private final PluginMessageBridge bridge;
    private final PluginConfig config;
    private final Map<UUID, Party> parties = new ConcurrentHashMap<>();
    private final Set<String> privateServers = ConcurrentHashMap.newKeySet();

    public PartyManager(ProxyServer server, PluginMessageBridge bridge, PluginConfig config) {
        this.server = server;
        this.bridge = bridge;
        this.config = config;
    }

    public Optional<Party> party(UUID member) { return Optional.ofNullable(parties.get(member)); }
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
        if (parties.containsKey(target)) throw new IllegalStateException("That player is already in a party.");
        if (party.members.size() + party.invites.size() >= MAX_PARTY_SIZE) {
            throw new IllegalStateException("Your party is full.");
        }
        party.invites.add(target);
    }

    public synchronized void accept(UUID player, UUID leader) {
        Party party = parties.get(leader);
        if (party == null || !party.invites.remove(player)) throw new IllegalStateException("You do not have a pending party invite from that player.");
        if (parties.containsKey(player)) leave(player);
        party.members.add(player);
        parties.put(player, party);
        broadcast(party, "<green>" + Text.escape(server.getPlayer(player).map(Player::getUsername).orElse("A player")) + " joined the party.");
    }

    public synchronized void deny(UUID player, UUID leader) {
        Party party = parties.get(leader);
        if (party == null || !party.invites.remove(player)) throw new IllegalStateException("You do not have a pending party invite from that player.");
    }

    public synchronized void kick(UUID leader, UUID target) {
        Party party = requireLeader(leader);
        if (!party.members.remove(target)) throw new IllegalStateException("That player is not in your party.");
        parties.remove(target);
        notify(target, "<red>You were removed from the party.");
        broadcast(party, "<gray>" + Text.escape(name(target)) + " was removed from the party.");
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
        String formatted = "<#E03CE0>[Party] <#FF55FF>" + Text.escape(sender.getUsername()) + " <dark_gray>┃ <white>" + Text.escape(message);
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
        return privateServers.contains(serverName);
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
        privateServers.add(serverName);
        bridge.send(destination, "PARTY_RESERVE_PRIVATE",
                "true", party.id.toString(), party.leader.toString());
    }

    private void releasePrivateServer(Party party) {
        String reservedServer = party.privateServer;
        if (reservedServer == null) return;
        server.getServer(reservedServer).ifPresent(old -> bridge.send(old, "PARTY_RESERVE_PRIVATE",
                "false", party.id.toString(), party.leader.toString()));
        privateServers.remove(reservedServer);
        party.privateServer = null;
    }

    private String currentServerName(UUID playerId) {
        return server.getPlayer(playerId).flatMap(Player::getCurrentServer)
                .map(connection -> connection.getServer().getServerInfo().getName()).orElse(null);
    }

    private boolean isManhuntServer(String serverName) {
        return serverName.regionMatches(true, 0, "manhunt-", 0, "manhunt-".length());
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
