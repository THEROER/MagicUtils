package sample;

import dev.ua.theroer.magicutils.config.annotations.Comment;
import dev.ua.theroer.magicutils.config.annotations.ConfigFile;
import dev.ua.theroer.magicutils.config.annotations.ConfigReloadable;
import dev.ua.theroer.magicutils.config.annotations.ConfigSection;
import dev.ua.theroer.magicutils.config.annotations.ConfigValue;
import dev.ua.theroer.magicutils.config.annotations.DefaultValue;
import dev.ua.theroer.magicutils.config.annotations.MaxValue;
import dev.ua.theroer.magicutils.config.annotations.MinValue;
import dev.ua.theroer.magicutils.config.annotations.SaveTo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@ConfigFile("config.yml")
@ConfigReloadable(sections = {"messages"})
public class MainConfig {
    public static final int DEFAULT_PORT = 25565;

    @ConfigValue("server.port")
    @Comment("Port the plugin listens on")
    @MinValue(1)
    @MaxValue(65535)
    private int port = DEFAULT_PORT;

    @ConfigValue(required = true)
    @Comment("  API token  ")
    private String token;

    @ConfigValue("mode")
    private Mode mode = Mode.FAST;

    @ConfigValue("ratio")
    @DefaultValue("0.5")
    private Double ratio;

    @ConfigValue("worlds")
    private List<String> worlds = List.of("world", "world_nether");

    @ConfigValue("modes")
    private List<Mode> modes = new ArrayList<>();

    @ConfigValue("enabled")
    private boolean enabled;

    @ConfigValue("computed")
    private long computed = System.currentTimeMillis();

    @ConfigValue("limits")
    private Map<String, Integer> limits = new HashMap<>();

    @ConfigValue("secret")
    @SaveTo("secrets/{server}.yml")
    private String secret = "changeme";

    @ConfigSection("messages")
    private Messages messages = new Messages();

    public enum Mode { FAST, SAFE }
}
