package de.voicecrack.voiceNationCore.commands;

import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import de.voicecrack.voiceNationCore.util.Text;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;

public final class RejoinCommand implements SimpleCommand {
    private final ProxyServer server;
    private final ConcurrentMap<UUID, ReconnectSession> sessions;

    public RejoinCommand(ProxyServer server, ConcurrentMap<UUID, ReconnectSession> sessions) {
        this.server = server;
        this.sessions = sessions;
    }

    @Override
    public void execute(Invocation invocation) {
        if (!(invocation.source() instanceof Player player) || invocation.arguments().length != 0) {
            invocation.source().sendMessage(Text.message("<red>You do not currently have an active match to rejoin.</red>"));
            return;
        }
        ReconnectSession session = sessions.get(player.getUniqueId());
        if (session == null || session.expiresAtMillis() <= System.currentTimeMillis()
                || !isManhuntServer(session.serverName())) {
            if (session != null) sessions.remove(player.getUniqueId(), session);
            player.sendMessage(Text.message("<red>You do not currently have an active match to rejoin.</red>"));
            return;
        }
        RegisteredServer destination = server.getServer(session.serverName()).orElse(null);
        if (destination == null) {
            player.sendMessage(Text.message("<red>Your Manhunt server is currently unavailable.</red>"));
            return;
        }
        player.getCurrentServer().ifPresentOrElse(current -> {
            if (current.getServer().equals(destination)) {
                player.sendMessage(Text.message("<yellow>You are already connected to your Manhunt server.</yellow>"));
                return;
            }
            player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                if (error != null || result == null || !result.isSuccessful()) {
                    player.sendMessage(Text.message("<red>Could not connect you to your Manhunt match.</red>"));
                }
            });
        }, () -> player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
            if (error != null || result == null || !result.isSuccessful()) {
                player.sendMessage(Text.message("<red>Could not connect you to your Manhunt match.</red>"));
            }
        }));
    }

    public static boolean isManhuntServer(String serverName) {
        return serverName != null && serverName.toLowerCase(Locale.ROOT).startsWith("manhunt-");
    }

    public record ReconnectSession(String serverName, long expiresAtMillis) { }
}
