package sample;

import dev.ua.theroer.magicutils.config.annotations.ConfigFile;
import dev.ua.theroer.magicutils.config.annotations.ConfigReloadable;
import dev.ua.theroer.magicutils.config.annotations.ConfigValue;

@ConfigFile("lang/{lang}.{ext}")
@ConfigReloadable
public class LangConfig extends BaseConfig {
    @ConfigValue
    private char prefix = '>';

    @ConfigValue
    private float scale = -1.5f;
}
