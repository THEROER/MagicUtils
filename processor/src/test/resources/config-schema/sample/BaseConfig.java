package sample;

import dev.ua.theroer.magicutils.config.annotations.ConfigValue;

public abstract class BaseConfig {
    @ConfigValue("version")
    protected int version = 2;
}
