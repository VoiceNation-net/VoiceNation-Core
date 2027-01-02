package de.voicecrack.voiceNationCore.commands;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import de.voicecrack.voiceNationCore.VoiceNationCore;
import de.voicecrack.voiceNationCore.util.Text;

import java.util.List;
import java.util.Locale;

public final class CoreAdminCommand implements SimpleCommand {
    private static final String PERMISSION = "voicenation.core.admin";

    private final VoiceNationCore plugin;

    public CoreAdminCommand(VoiceNationCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return invocation.source() instanceof ConsoleCommandSource
                || invocation.source().hasPermission(PERMISSION);
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        String[] args = invocation.arguments();
        if (args.length != 1 || !args[0].equalsIgnoreCase("reload")) {
            source.sendMessage(Text.message("<gray>Usage: <white>/vncore reload"));
            return;
        }
        if (plugin.reloadBadges()) {
            source.sendMessage(Text.message("<green>VoiceNation badges.yml reloaded."));
        } else {
            source.sendMessage(Text.message("<red>Could not reload badges.yml. Check the proxy log."));
        }
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        String[] args = invocation.arguments();
        if (args.length <= 1 && (args.length == 0 || "reload".startsWith(args[0].toLowerCase(Locale.ROOT)))) {
            return List.of("reload");
        }
        return List.of();
    }
}
