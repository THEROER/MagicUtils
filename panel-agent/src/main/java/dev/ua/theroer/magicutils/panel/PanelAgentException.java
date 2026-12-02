package dev.ua.theroer.magicutils.panel;

/**
 * A request the agent answers with a {@code PanelAgentError} instead of a result.
 */
public final class PanelAgentException extends Exception {
    private static final long serialVersionUID = 1L;

    /** {@code PANEL_AGENT_ERROR_CODE_TIMEOUT}. */
    public static final String TIMEOUT = "PANEL_AGENT_ERROR_CODE_TIMEOUT";
    /** {@code PANEL_AGENT_ERROR_CODE_NOT_SUPPORTED}. */
    public static final String NOT_SUPPORTED = "PANEL_AGENT_ERROR_CODE_NOT_SUPPORTED";
    /** {@code PANEL_AGENT_ERROR_CODE_INVALID}. */
    public static final String INVALID = "PANEL_AGENT_ERROR_CODE_INVALID";
    /** {@code PANEL_AGENT_ERROR_CODE_NOT_FOUND}. */
    public static final String NOT_FOUND = "PANEL_AGENT_ERROR_CODE_NOT_FOUND";
    /** {@code PANEL_AGENT_ERROR_CODE_INTERNAL}. */
    public static final String INTERNAL = "PANEL_AGENT_ERROR_CODE_INTERNAL";

    private final String code;

    /**
     * @param code a {@code PanelAgentErrorCode} name
     * @param message for a person
     */
    public PanelAgentException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** @return the {@code PanelAgentErrorCode} name */
    public String code() {
        return code;
    }
}
