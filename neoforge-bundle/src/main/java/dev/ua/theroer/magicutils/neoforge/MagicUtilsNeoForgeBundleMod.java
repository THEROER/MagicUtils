package dev.ua.theroer.magicutils.neoforge;

import dev.ua.theroer.magicutils.Logger;
import dev.ua.theroer.magicutils.bootstrap.MagicRuntime;
import dev.ua.theroer.magicutils.bootstrap.NeoForgeBootstrap;
import dev.ua.theroer.magicutils.commands.CommandRegistry;
import dev.ua.theroer.magicutils.diagnostics.DiagnosticsCommandSupport;
import dev.ua.theroer.magicutils.diagnostics.DiagnosticsService;
import dev.ua.theroer.magicutils.diagnostics.MagicUtilsBundleCommand;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRegistry;
import dev.ua.theroer.magicutils.logger.LoggerCore;
import dev.ua.theroer.magicutils.panel.PanelAgentHost;
import dev.ua.theroer.magicutils.panel.PanelAgentService;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

/**
 * Standalone MagicUtils NeoForge mod. Boots a shared {@link MagicRuntime} via
 * {@link NeoForgeBootstrap}, enables diagnostics and registers the
 * {@code /magicutils} (alias {@code mu}) command with diagnostics sub-commands —
 * the NeoForge counterpart of the Bukkit and Fabric bundles.
 *
 * <p>Shipped as its own mod (own {@code neoforge.mods.toml}) so consumer mods can
 * jar-in-jar it and get the shared runtime + command without shading MagicUtils
 * into their own classes.</p>
 */
@Mod(MagicUtilsNeoForgeBundleMod.MOD_ID)
public final class MagicUtilsNeoForgeBundleMod {
    public static final String MOD_ID = "magicutils";
    private static final String MOD_NAME = "MagicUtils";

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MOD_NAME);

    private MagicRuntime runtime;
    private PanelAgentHost panelAgent;

    public MagicUtilsNeoForgeBundleMod(IEventBus modEventBus, ModContainer modContainer) {
        NeoForgeBootstrap.RuntimeResult bootstrap = NeoForgeBootstrap
                .forMod(MOD_NAME, ServerLifecycleHooks::getCurrentServer)
                // Own language scope so the command's `@magicutils.*` descriptions
                // resolve, without touching the global Messages manager consumer
                // mods rely on (mirrors the Fabric bundle's settings).
                .initLanguage(true)
                .registerMessages(true)
                .addMagicUtilsMessages(true)
                .bindLoggerLanguage(false)
                .setMessagesManager(false)
                .enableCommands()
                .enableDiagnostics()
                .permissionPrefix("magicutils")
                .buildRuntime();
        this.runtime = bootstrap.runtime();

        Logger logger = bootstrap.logger();
        LoggerCore loggerCore = logger != null ? logger.getCore() : null;
        CommandRegistry commandRegistry = bootstrap.commandRegistry();
        final String bundleVersion = resolveBundleVersion(modContainer);

        if (commandRegistry != null) {
            // Register the diagnostics suite-name parser once (so
            // `/magicutils diagnostics suite <name>` resolves). The command
            // manager exists as soon as commands are enabled.
            DiagnosticsCommandSupport.registerTypeParsers(commandRegistry.commandManager());
            NeoForge.EVENT_BUS.addListener((RegisterCommandsEvent event) ->
                    CommandRegistry.registerAll(MOD_NAME, event.getDispatcher(),
                            new MagicUtilsBundleCommand(
                                    loggerCore,
                                    bundleVersion,
                                    MagicUtilsConsumerRegistry::snapshot,
                                    MagicUtilsConsumerRegistry::find,
                                    this::diagnosticsService,
                                    commandRegistry::commandManager)));
        }

        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> {
            // The LeavePanel agent: the socket opens while plugins/MagicUtils/panel-agent.yml
            // (server-relative, the one path the panel writes on every platform) says so.
            MinecraftServer server = event.getServer();
            Path serverDir = FMLPaths.GAMEDIR.get();
            panelAgent = PanelAgentHost.onServerThread(serverDir, server,
                    () -> server.getCommands().getDispatcher(), server::createCommandSourceStack,
                    () -> panelSources(serverDir, bundleVersion),
                    commandRegistry != null ? commandRegistry.commandManager().getTypeParserRegistry()::parseSuggestionFiltered
                            : null,
                    LOG::info, LOG::warn);
            panelAgent.start();
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> {
            if (panelAgent != null) {
                panelAgent.stop();
                panelAgent = null;
            }
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent event) -> {
            MagicRuntime current = runtime;
            if (current != null) {
                current.close();
                runtime = null;
            }
        });
    }

    private static String resolveBundleVersion(ModContainer modContainer) {
        try {
            return modContainer.getModInfo().getVersion().toString();
        } catch (RuntimeException versionError) {
            // Defensive: reading the version can resolve a maven range against the
            // game version, which is unavailable this early on some setups. Fall back
            // rather than aborting the mod constructor.
            return "unknown";
        }
    }

    /** The config bridges of this bundle and of every consumer mod, for the panel agent. */
    private List<PanelAgentService.ConfigSource> panelSources(Path serverDir, String bundleVersion) {
        List<MagicUtilsConsumerRegistry.ConfigPanel> panels = new ArrayList<>();
        MagicRuntime current = runtime;
        if (current != null && current.configManager() != null) {
            panels.add(new MagicUtilsConsumerRegistry.ConfigPanel(MOD_NAME, bundleVersion,
                    current.configManager().panelEndpoint()));
        }
        panels.addAll(MagicUtilsConsumerRegistry.configPanels());
        List<PanelAgentService.ConfigSource> out = new ArrayList<>();
        for (MagicUtilsConsumerRegistry.ConfigPanel panel : panels) {
            PanelAgentService.ConfigSource source =
                    PanelAgentHost.source(serverDir, panel.pluginName(), panel.version(), panel.endpoint());
            if (source != null) {
                out.add(source);
            }
        }
        return out;
    }

    private DiagnosticsService diagnosticsService() {
        MagicRuntime current = runtime;
        if (current == null) {
            return null;
        }
        return current.findComponent(DiagnosticsService.class).orElse(null);
    }
}
