package dev.ua.theroer.magicutils.processor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The {@code lh-config-catalog/plugin/v1} document {@link ConfigSchemaProcessor} writes:
 * one entry per key in exactly the shape of a LeavePanel config catalog entry
 * (workload-runtime {@code catalog/schema/plugin-schema.schema.json}), written
 * without a JSON library because the processor has no dependencies.
 */
final class ConfigSchemaJson {
    static final String SCHEMA = "lh-config-catalog/plugin/v1";

    private ConfigSchemaJson() {
    }

    /** One config file of the plugin, keyed by its path relative to the data folder. */
    static final class FileSchema {
        final String file;
        final String format;
        final Map<List<String>, Entry> entries = new TreeMap<>(ConfigSchemaJson::comparePaths);

        FileSchema(String file, String format) {
            this.file = file;
            this.format = format;
        }
    }

    /** One key. Unknown parts stay null and are left out of the document. */
    static final class Entry {
        List<String> path;
        String type;
        Object defaultValue;
        Double min;
        Double max;
        List<String> enumValues;
        String category;
        String valueSource;
        String description;
        String apply;
        boolean required;
        /** Colour markup of a string value ({@code minimessage}); null = plain. */
        String markup;
    }

    static int comparePaths(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).compareTo(b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    static String document(Collection<FileSchema> files, String locale, String upstreamVersion) {
        StringBuilder out = new StringBuilder();
        out.append("{\"schema\":").append(string(SCHEMA)).append(",\"files\":[");
        boolean firstFile = true;
        for (FileSchema f : files) {
            if (!firstFile) {
                out.append(',');
            }
            firstFile = false;
            out.append("{\"file\":").append(string(f.file));
            if (f.format != null) {
                out.append(",\"format\":").append(string(f.format));
            }
            out.append(",\"entries\":[");
            boolean firstEntry = true;
            for (Entry e : f.entries.values()) {
                if (!firstEntry) {
                    out.append(',');
                }
                firstEntry = false;
                entry(out, e, locale, upstreamVersion);
            }
            out.append("]}");
        }
        return out.append("]}\n").toString();
    }

    private static void entry(StringBuilder out, Entry e, String locale, String upstreamVersion) {
        out.append("{\"path\":").append(value(e.path));
        out.append(",\"type\":").append(string(e.type));
        if (e.defaultValue != null) {
            out.append(",\"default\":").append(value(e.defaultValue));
        }
        boolean constrained = e.min != null || e.max != null || e.enumValues != null;
        if (constrained) {
            out.append(",\"constraints\":{");
            List<String> parts = new ArrayList<>();
            if (e.min != null) {
                parts.add("\"min\":" + value(e.min));
            }
            if (e.max != null) {
                parts.add("\"max\":" + value(e.max));
            }
            if (e.enumValues != null) {
                parts.add("\"enum\":" + value(e.enumValues));
            }
            parts.add("\"origin\":" + string("plugin"));
            out.append(String.join(",", parts)).append('}');
        }
        out.append(",\"category\":").append(string(e.category));
        if (e.valueSource != null) {
            out.append(",\"value_source\":").append(string(e.valueSource));
        }
        if (e.description != null) {
            out.append(",\"descriptions\":{").append(string(locale)).append(":{")
                    .append("\"text\":").append(string(e.description))
                    .append(",\"source\":").append(string("plugin"))
                    .append(",\"licence\":").append(string("NOASSERTION"))
                    .append(",\"url\":").append(string(""))
                    .append(",\"upstream_version\":").append(string(upstreamVersion))
                    .append(",\"machine\":false,\"reviewed\":false}}");
        }
        if (e.apply != null) {
            out.append(",\"apply\":").append(string(e.apply));
        }
        if (e.required) {
            out.append(",\"required\":true");
        }
        if (e.markup != null) {
            out.append(",\"markup\":").append(string(e.markup));
        }
        out.append('}');
    }

    static String value(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Boolean) {
            return v.toString();
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return "null";
            }
            return Double.toString(d);
        }
        if (v instanceof Number) {
            return Long.toString(((Number) v).longValue());
        }
        if (v instanceof Collection) {
            StringBuilder b = new StringBuilder("[");
            boolean first = true;
            for (Object item : (Collection<?>) v) {
                if (!first) {
                    b.append(',');
                }
                first = false;
                b.append(value(item));
            }
            return b.append(']').toString();
        }
        return string(v.toString());
    }

    static String string(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }
}
