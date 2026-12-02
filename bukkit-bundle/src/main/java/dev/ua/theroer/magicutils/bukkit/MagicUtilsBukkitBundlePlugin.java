package dev.ua.theroer.magicutils.bukkit;

import dev.ua.theroer.magicutils.Logger;
import dev.ua.theroer.magicutils.bootstrap.BukkitBootstrap;
import dev.ua.theroer.magicutils.bootstrap.MagicRuntime;
import dev.ua.theroer.magicutils.commands.CommandRegistry;
import dev.ua.theroer.magicutils.diagnostics.DiagnosticsCommandSupport;
import dev.ua.theroer.magicutils.diagnostics.DiagnosticsService;
import dev.ua.theroer.magicutils.diagnostics.MagicUtilsBundleCommand;
import dev.ua.theroer.magicutils.platform.bukkit.BukkitMagicUtilsConsumerRegistry;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerInfo;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

/**
 * Shared MagicUtils runtime plugin for Bukkit/Paper servers.
 */
public final class MagicUtilsBukkitBundlePlugin extends JavaPlugin {
    private MagicRuntime runtime;
    private BukkitPanelAgent panelAgent;

    /**
     * A registered consumer: the plugin plus a supplier that rebuilds its
     * registry payload from the live runtime on demand. Kept instead of a frozen
     * {@link MagicUtilsConsumerInfo} so {@code /magicutils mods} reads the
     * consumer's current command/component state at query time.
     */
    private record ConsumerRegistration(JavaPlugin plugin, Supplier<Map<String, Object>> payloadSupplier) {
        MagicUtilsConsumerInfo toInfo() {
            return BukkitMagicUtilsConsumerRegistry.consumerInfo(plugin, payloadSupplier.get());
        }
    }

    private final Map<String, ConsumerRegistration> sharedRuntimeConsumers = new ConcurrentHashMap<>();

    /**
     * Creates a new instance of the MagicUtils bundle plugin.
     * Required by the Bukkit platform to initialize the plugin.
     */
    public MagicUtilsBukkitBundlePlugin() {
    }

    @Override
    public void onEnable() {
        BukkitBootstrap.RuntimeResult bootstrap = BukkitBootstrap.forPlugin(this)
                .initLanguage(false)
                .bindLoggerLanguage(false)
                .setMessagesManager(false)
                .registerMessages(false)
                .addMagicUtilsMessages(false)
                .enableCommands()
                .enableDiagnostics()
                .permissionPrefix("magicutils")
                .buildRuntime();
        runtime = bootstrap.runtime();

        Logger logger = bootstrap.logger();
        CommandRegistry commandRegistry = bootstrap.commandRegistry();
        if (commandRegistry != null) {
            // Register the diagnostics suite-name parser so `/magicutils diagnostics suite <name>` resolves.
            DiagnosticsCommandSupport.registerTypeParsers(commandRegistry.commandManager());
            commandRegistry.registerCommand(new MagicUtilsBundleCommand(
                    logger != null ? logger.getCore() : null,
                    getPluginMeta().getVersion(),
                    this::snapshotSharedRuntimeConsumers,
                    this::findSharedRuntimeConsumer,
                    this::diagnosticsService,
                    commandRegistry::commandManager));
        }
        panelAgent = new BukkitPanelAgent(this, runtime.platform(), this::panelEndpoints,
                commandRegistry != null ? commandRegistry.commandManager().getTypeParserRegistry() : null);
        panelAgent.start();
        getLogger().info("MagicUtils Bukkit bundle loaded.");
    }

    @Override
    public void onDisable() {
        if (panelAgent != null) {
            panelAgent.stop();
            panelAgent = null;
        }
        sharedRuntimeConsumers.clear();
        if (runtime != null) {
            runtime.close();
            runtime = null;
        }
    }

    public void registerSharedRuntimeConsumer(JavaPlugin plugin, Supplier<Map<String, Object>> payloadSupplier) {
        if (plugin == null || plugin == this || payloadSupplier == null) {
            return;
        }
        sharedRuntimeConsumers.put(normalizeKey(plugin.getName()), new ConsumerRegistration(plugin, payloadSupplier));
    }

    public void unregisterSharedRuntimeConsumer(JavaPlugin plugin) {
        if (plugin == null || plugin == this) {
            return;
        }
        sharedRuntimeConsumers.remove(normalizeKey(plugin.getName()));
    }

    public List<MagicUtilsConsumerInfo> snapshotSharedRuntimeConsumers() {
        List<MagicUtilsConsumerInfo> consumers = new ArrayList<>(sharedRuntimeConsumers.size());
        for (ConsumerRegistration registration : sharedRuntimeConsumers.values()) {
            consumers.add(registration.toInfo());
        }
        consumers.sort(Comparator.comparing(MagicUtilsConsumerInfo::pluginName, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(consumers);
    }

    /**
     * Returns the diagnostics service from the shared runtime, or {@code null} when unavailable.
     *
     * @return the diagnostics service or {@code null}
     */
    public @Nullable DiagnosticsService diagnosticsService() {
        MagicRuntime current = runtime;
        if (current == null) {
            return null;
        }
        return current.findComponent(DiagnosticsService.class).orElse(null);
    }

    public @Nullable MagicUtilsConsumerInfo findSharedRuntimeConsumer(String pluginName) {
        if (pluginName == null || pluginName.isBlank()) {
            return null;
        }
        ConsumerRegistration registration = sharedRuntimeConsumers.get(normalizeKey(pluginName));
        return registration != null ? registration.toInfo() : null;
    }

    /** The config bridges of this bundle and of every consumer, for the panel agent. */
    @SuppressWarnings("unchecked")
    private List<Map.Entry<Plugin, BiFunction<String, Map<String, Object>, Map<String, Object>>>> panelEndpoints() {
        List<Map.Entry<Plugin, BiFunction<String, Map<String, Object>, Map<String, Object>>>> out = new ArrayList<>();
        MagicRuntime current = runtime;
        if (current != null && current.configManager() != null) {
            out.add(Map.entry(this, current.configManager().panelEndpoint()));
        }
        for (ConsumerRegistration registration : sharedRuntimeConsumers.values()) {
            Object endpoint = registration.payloadSupplier().get().get(MagicUtilsConsumerInfo.KEY_CONFIG_PANEL);
            if (endpoint instanceof BiFunction<?, ?, ?> bridge) {
                out.add(Map.entry(registration.plugin(),
                        (BiFunction<String, Map<String, Object>, Map<String, Object>>) bridge));
            }
        }
        return out;
    }

    private static String normalizeKey(String pluginName) {
        return pluginName.trim().toLowerCase(Locale.ROOT);
    }
}
