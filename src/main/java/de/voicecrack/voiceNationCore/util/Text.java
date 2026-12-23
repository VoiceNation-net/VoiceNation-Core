package de.voicecrack.voiceNationCore.util;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

public final class Text {
    public static final String PREFIX = "<gradient:#E03CE0:#FF55FF><bold>VoiceNation</bold></gradient> <dark_gray>┃ <gray>";
    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();

    private Text() {}

    public static Component message(String message) {
        return MINI_MESSAGE.deserialize(PREFIX + message);
    }

    public static Component raw(String message) {
        return MINI_MESSAGE.deserialize(message);
    }

    public static String escape(String input) {
        return MINI_MESSAGE.escapeTags(input == null ? "" : input);
    }
}
