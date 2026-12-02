package dev.ua.theroer.magicutils.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to provide autocomplete suggestions for command arguments.
 *
 * <p>On a config field ({@code @ConfigValue}) it names the values a LeavePanel config
 * form suggests for that key; there only sources that need no command context work
 * (special sources such as {@code @worlds} or {@code @players}, static values), not
 * method names.
 */
@Target({ElementType.PARAMETER, ElementType.FIELD})
@Retention(RetentionPolicy.RUNTIME)
public @interface Suggest {
    /**
     * Sources of suggestions for autocomplete.
     * Can contain method names, special arguments, static lists, or combined
     * sources.
     * 
     * @return the suggestion sources
     */
    String[] value();

    /**
     * Whether permission is required to display suggestions.
     * If true, permission will be checked for each suggestion.
     * 
     * @return true if permission is required for suggestions
     */
    boolean permission() default false;

    /**
     * Names of arguments whose parsed values should be available when generating suggestions.
     * These arguments must appear before the current argument in the command signature.
     *
     * @return array of argument names
     */
    String[] contextArgs() default {};
}