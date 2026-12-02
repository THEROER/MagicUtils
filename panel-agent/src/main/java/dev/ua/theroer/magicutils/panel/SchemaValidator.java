package dev.ua.theroer.magicutils.panel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Checks a value against one entry of a plugin's config schema (the
 * {@code lh-config-catalog/plugin/v1} entry the MagicUtils processor writes): its
 * {@code type}, {@code constraints.min/max/enum} and {@code required}, as MagicUtils
 * reads the key ({@code enum} names case-insensitively, like its EnumAdapter).
 */
public final class SchemaValidator {
    /** {@code PANEL_AGENT_FIELD_ERROR_KIND_TYPE}. */
    public static final String TYPE = "PANEL_AGENT_FIELD_ERROR_KIND_TYPE";
    /** {@code PANEL_AGENT_FIELD_ERROR_KIND_RANGE}. */
    public static final String RANGE = "PANEL_AGENT_FIELD_ERROR_KIND_RANGE";
    /** {@code PANEL_AGENT_FIELD_ERROR_KIND_ENUM}. */
    public static final String ENUM = "PANEL_AGENT_FIELD_ERROR_KIND_ENUM";
    /** {@code PANEL_AGENT_FIELD_ERROR_KIND_REQUIRED}. */
    public static final String REQUIRED = "PANEL_AGENT_FIELD_ERROR_KIND_REQUIRED";

    /**
     * A {@code PanelAgentFieldError}.
     *
     * @param kind a {@code PanelAgentFieldErrorKind} name
     * @param message for a person
     */
    public record FieldError(String kind, String message) {
    }

    private SchemaValidator() {
    }

    /**
     * @param entry the schema entry
     * @param value the value; JSON null or absent is "no value"
     * @return the first problem, or null when the value is acceptable
     */
    public static FieldError check(JsonObject entry, JsonElement value) {
        if (value == null || value.isJsonNull()) {
            JsonElement required = entry.get("required");
            return required != null && required.isJsonPrimitive() && required.getAsBoolean()
                    ? new FieldError(REQUIRED, "a value is required") : null;
        }
        String type = entry.has("type") ? entry.get("type").getAsString() : "unknown";
        JsonObject constraints = entry.has("constraints") && entry.get("constraints").isJsonObject()
                ? entry.getAsJsonObject("constraints") : new JsonObject();
        return check(type, constraints, value, "");
    }

    private static FieldError check(String type, JsonObject constraints, JsonElement value, String where) {
        if (type.startsWith("list<") && type.endsWith(">")) {
            if (!value.isJsonArray()) {
                return new FieldError(TYPE, where + "expected a list");
            }
            String item = type.substring(5, type.length() - 1);
            JsonArray items = value.getAsJsonArray();
            for (int i = 0; i < items.size(); i++) {
                FieldError error = check(item, constraints, items.get(i), where + "item " + (i + 1) + ": ");
                if (error != null) {
                    return error;
                }
            }
            return null;
        }
        switch (type) {
            case "bool":
                return isBoolean(value) ? null : new FieldError(TYPE, where + "expected true or false");
            case "int": {
                BigDecimal number = number(value);
                if (number == null || number.stripTrailingZeros().scale() > 0) {
                    return new FieldError(TYPE, where + "expected a whole number");
                }
                return range(constraints, number, where);
            }
            case "float": {
                BigDecimal number = number(value);
                if (number == null) {
                    return new FieldError(TYPE, where + "expected a number");
                }
                return range(constraints, number, where);
            }
            case "string":
                if (!isString(value)) {
                    return new FieldError(TYPE, where + "expected text");
                }
                return allowed(constraints, value.getAsString(), false, where);
            case "enum":
                if (!isString(value)) {
                    return new FieldError(TYPE, where + "expected one of the allowed values");
                }
                return allowed(constraints, value.getAsString(), true, where);
            case "map":
                return value.isJsonObject() ? null : new FieldError(TYPE, where + "expected a mapping");
            default:
                // "unknown": a custom adapter decides; nothing to check here.
                return null;
        }
    }

    private static boolean isBoolean(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
    }

    private static boolean isString(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static BigDecimal number(JsonElement value) {
        if (!value.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (!primitive.isNumber()) {
            return null;
        }
        try {
            return new BigDecimal(primitive.getAsString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static FieldError range(JsonObject constraints, BigDecimal number, String where) {
        BigDecimal min = constraints.has("min") ? number(constraints.get("min")) : null;
        BigDecimal max = constraints.has("max") ? number(constraints.get("max")) : null;
        if (min != null && number.compareTo(min) < 0) {
            return new FieldError(RANGE, where + "at least " + min.stripTrailingZeros().toPlainString());
        }
        if (max != null && number.compareTo(max) > 0) {
            return new FieldError(RANGE, where + "at most " + max.stripTrailingZeros().toPlainString());
        }
        return null;
    }

    private static FieldError allowed(JsonObject constraints, String value, boolean ignoreCase, String where) {
        if (!constraints.has("enum") || !constraints.get("enum").isJsonArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (JsonElement allowed : constraints.getAsJsonArray("enum")) {
            String text = allowed.getAsString();
            values.add(text);
            boolean match = ignoreCase
                    ? text.toUpperCase(Locale.ROOT).equals(value.toUpperCase(Locale.ROOT))
                    : text.equals(value);
            if (match) {
                return null;
            }
        }
        return new FieldError(ENUM, where + "one of " + String.join(", ", values));
    }
}
