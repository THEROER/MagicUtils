package sample;

import java.util.List;

import dev.ua.theroer.magicutils.config.annotations.Comment;
import dev.ua.theroer.magicutils.config.annotations.ConfigMessage;
import dev.ua.theroer.magicutils.config.annotations.ConfigValue;
import net.kyori.adventure.text.Component;

public class Messages {
    @ConfigValue("join")
    @Comment("Shown on join\nsecond line")
    @ConfigMessage
    private String join = "<green>Welcome, {player}!";

    @ConfigValue("quit.text")
    private String quit = "Bye";

    @ConfigValue("motd")
    @ConfigMessage
    private List<String> motd;

    @ConfigValue("banner")
    private Component banner;

    @ConfigValue("count")
    @ConfigMessage
    private int count = 3;
}
