package sample;

import dev.ua.theroer.magicutils.config.annotations.Comment;
import dev.ua.theroer.magicutils.config.annotations.ConfigValue;

public class Messages {
    @ConfigValue("join")
    @Comment("Shown on join\nsecond line")
    private String join = "Welcome, {player}!";

    @ConfigValue("quit.text")
    private String quit = "Bye";
}
