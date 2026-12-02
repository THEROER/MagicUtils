package dev.ua.theroer.magicutils.config.annotations;

import java.lang.annotation.*;

/**
 * Marks a {@code String} (or a list of strings) config value as a MiniMessage
 * text: a message the plugin parses with MiniMessage, such as
 * {@code "<red>No permission"}.
 *
 * <p>The config itself reads and writes the value as a plain string; the mark
 * is for tools. The plugin's config schema
 * ({@code META-INF/magicutils/config-schema/<module>-<hash>.json}, written by
 * {@code ConfigSchemaProcessor}) records it as {@code "markup": "minimessage"},
 * so a panel edits the value with a colour palette and a live preview instead
 * of guessing from its content. A field of type Adventure {@code Component}
 * (stored as MiniMessage) is marked without this annotation.
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ConfigMessage {
}
