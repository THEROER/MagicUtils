package dev.ua.theroer.magicutils.panel;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * {@code complete} by a Brigadier dispatcher: {@code getCompletionSuggestions} on the
 * text before the cursor, answered as a {@code PanelAgentCompleteResult}. Brigadier
 * counts in Java chars, which are the UTF-16 code units a browser counts.
 */
public final class BrigadierCompleter {
    /** Most items an answer holds. */
    public static final int MAX_ITEMS = 200;
    private static final String COMMAND = "PANEL_AGENT_COMPLETION_KIND_COMMAND";
    private static final String LITERAL = "PANEL_AGENT_COMPLETION_KIND_LITERAL";
    private static final String ARGUMENT = "PANEL_AGENT_COMPLETION_KIND_ARGUMENT";

    private BrigadierCompleter() {
    }

    /**
     * @param dispatcher the server's dispatcher
     * @param source the console's command source
     * @param line the console line, with or without a leading "/"
     * @param cursor UTF-16 index into {@code line}
     * @param timeout how long to wait for asynchronous suggestion providers
     * @param <S> the source type
     * @return the result, canonical JSON
     * @throws PanelAgentException TIMEOUT when the providers do not finish in time
     */
    public static <S> JsonObject complete(CommandDispatcher<S> dispatcher, S source, String line, int cursor,
                                          Duration timeout) throws PanelAgentException {
        int offset = line.startsWith("/") ? 1 : 0;
        int at = at(line, cursor);
        int textCursor = Math.max(0, at - offset);
        String before = line.substring(offset, Math.max(offset, at));

        ParseResults<S> parse = dispatcher.parse(before, source);
        Suggestions suggestions;
        try {
            suggestions = dispatcher.getCompletionSuggestions(parse, textCursor)
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "suggestion providers did not finish");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "interrupted");
        } catch (ExecutionException e) {
            throw new PanelAgentException(PanelAgentException.INTERNAL, String.valueOf(e.getCause()));
        }

        CommandNode<S> parent = null;
        try {
            parent = parse.getContext().findSuggestionContext(textCursor).parent;
        } catch (IllegalStateException ignored) {
            // No node before the cursor: nothing to classify by.
        }
        Set<String> literals = new HashSet<>();
        boolean closed = parent != null && !parent.getChildren().isEmpty();
        if (parent != null) {
            for (CommandNode<S> child : parent.getChildren()) {
                if (child instanceof LiteralCommandNode<S> literal) {
                    literals.add(literal.getLiteral());
                } else {
                    closed = false;
                }
            }
        }
        boolean rootLevel = parent == dispatcher.getRoot();
        return result(suggestions, line, at, offset,
                text -> rootLevel ? COMMAND : literals.contains(text) ? LITERAL : ARGUMENT, closed);
    }

    /**
     * {@code complete} from suggestions a platform computed itself (for example Velocity's
     * {@code CommandManager.offerBrigadierSuggestions}), when its dispatcher is out of
     * reach: a suggestion at the start of the line is a command, any other an argument,
     * and the list is never {@code complete}.
     *
     * @param suggestions suggestions for the text before the cursor, without a leading "/"
     * @param line the console line, with or without a leading "/"
     * @param cursor UTF-16 index into {@code line}
     * @return the result, canonical JSON
     */
    public static JsonObject fromSuggestions(Suggestions suggestions, String line, int cursor) {
        int offset = line.startsWith("/") ? 1 : 0;
        int at = at(line, cursor);
        boolean command = !suggestions.isEmpty() && suggestions.getRange().getStart() == 0;
        return result(suggestions, line, at, offset, text -> command ? COMMAND : ARGUMENT, false);
    }

    /** The text before {@code cursor} that a dispatcher parses: no leading "/". */
    public static String textBefore(String line, int cursor) {
        int offset = line.startsWith("/") ? 1 : 0;
        return line.substring(offset, Math.max(offset, at(line, cursor)));
    }

    /** {@code cursor} clamped to the line, never between the halves of a surrogate pair. */
    private static int at(String line, int cursor) {
        int at = Math.max(0, Math.min(cursor, line.length()));
        if (at > 0 && at < line.length() && Character.isLowSurrogate(line.charAt(at))
                && Character.isHighSurrogate(line.charAt(at - 1))) {
            at--;
        }
        return at;
    }

    private static JsonObject result(Suggestions suggestions, String line, int at, int offset,
                                     Function<String, String> kind, boolean closed) {
        JsonArray items = new JsonArray();
        boolean cut = false;
        for (Suggestion suggestion : suggestions.getList()) {
            if (items.size() == MAX_ITEMS) {
                cut = true;
                break;
            }
            JsonObject item = new JsonObject();
            item.addProperty("text", suggestion.getText());
            if (suggestion.getTooltip() != null && !suggestion.getTooltip().getString().isEmpty()) {
                item.addProperty("tooltip", suggestion.getTooltip().getString());
            }
            item.addProperty("kind", kind.apply(suggestion.getText()));
            items.add(item);
        }

        int from = suggestions.isEmpty() ? wordStart(line, at, offset) : suggestions.getRange().getStart() + offset;
        JsonObject range = new JsonObject();
        range.addProperty("from", Math.min(from, at));
        range.addProperty("to", wordEnd(line, at));
        JsonObject result = new JsonObject();
        result.add("range", range);
        result.add("items", items);
        result.addProperty("complete", closed && !cut);
        return result;
    }

    private static int wordStart(String line, int at, int offset) {
        int start = at;
        while (start > offset && line.charAt(start - 1) != ' ') {
            start--;
        }
        return start;
    }

    private static int wordEnd(String line, int at) {
        int end = at;
        while (end < line.length() && line.charAt(end) != ' ') {
            end++;
        }
        return end;
    }
}
