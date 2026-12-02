package dev.ua.theroer.magicutils.panel;

import com.google.gson.JsonObject;

/**
 * Answers one op of the panel agent socket.
 */
@FunctionalInterface
public interface PanelAgentHandler {
    /**
     * @param op the op's JSON name ({@link PanelAgentProtocol#OPS})
     * @param request the op's request message, canonical JSON
     * @return the op's result message, canonical JSON
     * @throws PanelAgentException to answer a {@code PanelAgentError}
     */
    JsonObject handle(String op, JsonObject request) throws PanelAgentException;
}
