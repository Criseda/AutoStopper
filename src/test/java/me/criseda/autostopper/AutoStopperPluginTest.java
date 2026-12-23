package me.criseda.autostopper;

import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.EventManager;
import com.velocitypowered.api.scheduler.Scheduler;
import com.velocitypowered.api.scheduler.Scheduler.TaskBuilder;
import com.velocitypowered.api.scheduler.ScheduledTask;
import me.criseda.autostopper.commands.AutoStopperCommand;
import me.criseda.autostopper.config.AutoStopperConfig;
import me.criseda.autostopper.config.ConfigLoadResult;
import me.criseda.autostopper.config.ConfigSnapshot;
import me.criseda.autostopper.config.ServerMapping;
import me.criseda.autostopper.executor.AutoStopperExecutor;
import me.criseda.autostopper.listeners.ConnectionListener;
import me.criseda.autostopper.lifecycle.ServerLifecycleCoordinator;
import me.criseda.autostopper.operational.OperationalStatusService;
import me.criseda.autostopper.operational.PreflightSummary;
import me.criseda.autostopper.server.ActivityTracker;
import me.criseda.autostopper.server.ServerManager;
import me.criseda.autostopper.telemetry.LifecycleTelemetry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class AutoStopperPluginTest {

    // Use a real temporary directory instead of a mock
    @TempDir
    Path tempDir;

    @Mock
    private ProxyServer server;

    @Mock
    private Logger logger;

    @Mock
    private PluginContainer pluginContainer;

    @Mock
    private EventManager eventManager;

    @Mock
    private CommandManager commandManager;

    @Mock
    private CommandMeta.Builder commandMetaBuilder;

    @Mock
    private CommandMeta commandMeta;

    @Mock
    private AutoStopperConfig config;

    @Mock
    private ServerManager serverManager;

    @Mock
    private ActivityTracker activityTracker;

    @Mock
    private ServerLifecycleCoordinator lifecycleCoordinator;

    // Add mocks for scheduler
    @Mock
    private Scheduler scheduler;

    @Mock
    private TaskBuilder taskBuilder;

    @Mock
    private TaskBuilder repeatingTaskBuilder;

    @Mock
    private ScheduledTask scheduledTask;

    private AutoStopperPlugin plugin;
    @BeforeEach
    void setUp() {
        // Mock chain
        when(server.getEventManager()).thenReturn(eventManager);
        when(server.getCommandManager()).thenReturn(commandManager);
        when(commandManager.metaBuilder(anyString())).thenReturn(commandMetaBuilder);

        // Fix for the varargs version of aliases()
        when(commandMetaBuilder.aliases(any(String[].class))).thenReturn(commandMetaBuilder);

        when(commandMetaBuilder.plugin(any())).thenReturn(commandMetaBuilder);
        when(commandMetaBuilder.build()).thenReturn(commandMeta);

        // Setup scheduler mock chain
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.buildTask(any(), any(Runnable.class))).thenReturn(taskBuilder);
        when(taskBuilder.repeat(anyLong(), any(TimeUnit.class))).thenReturn(repeatingTaskBuilder);
        when(repeatingTaskBuilder.schedule()).thenReturn(scheduledTask);

        // Create plugin instance with real temp directory
        plugin = new AutoStopperPlugin(server, logger, tempDir, pluginContainer);

    }

    @Test
    void testOnProxyInitialize() {
        // Prepare
        ProxyInitializeEvent event = mock(ProxyInitializeEvent.class);
        
        // Create mocks for the objects that will be created during initialization
        AutoStopperConfig mockConfig = mock(AutoStopperConfig.class);
        ServerManager mockServerManager = mock(ServerManager.class);
        ActivityTracker mockActivityTracker = mock(ActivityTracker.class);
        ServerLifecycleCoordinator mockLifecycleCoordinator = mock(ServerLifecycleCoordinator.class);
        OperationalStatusService mockOperationalStatus = mock(OperationalStatusService.class);
        AutoStopperExecutor mockExecutor = mock(AutoStopperExecutor.class);
        ConfigSnapshot initialSnapshot = ConfigSnapshot.emptyDefault();
        when(mockConfig.loadConfig()).thenReturn(ConfigLoadResult.success(initialSnapshot));
        lenient().when(mockConfig.snapshot()).thenReturn(initialSnapshot);
        
        // Create a partial mock of the plugin to stub out the object creation
        AutoStopperPlugin spyPlugin = spy(plugin);
        
        // Stub the creation of new objects
        doReturn(mockConfig).when(spyPlugin).createConfig();
        doReturn(mockExecutor).when(spyPlugin).createExecutor();
        doReturn(mockServerManager).when(spyPlugin).createServerManager(mockConfig, mockExecutor);
        doReturn(mockLifecycleCoordinator).when(spyPlugin).createLifecycleCoordinator(eq(mockServerManager), eq(mockExecutor), any());
        doReturn(mockOperationalStatus).when(spyPlugin)
                .createOperationalStatusService(mockServerManager, mockLifecycleCoordinator);
        doReturn(mockActivityTracker).when(spyPlugin)
                .createActivityTracker(eq(mockConfig), eq(mockServerManager), eq(mockExecutor), eq(mockLifecycleCoordinator), any());
        when(mockOperationalStatus.runPreflight(initialSnapshot, "startup"))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(
                        new PreflightSummary(0, 0)));
        
        // Execute
        spyPlugin.onProxyInitialize(event);
        
        // Verify
        verify(logger).info("AutoStopper plugin initializing...");
        verify(logger).info("AutoStopper plugin initialized!");
        verify(eventManager).register(eq(spyPlugin), any(ConnectionListener.class));
        verify(commandManager).register(eq(commandMeta), any(AutoStopperCommand.class));
        verify(commandManager, never()).unregister(anyString());
        verify(mockActivityTracker).startInactivityCheck();
        verify(mockOperationalStatus).runPreflight(initialSnapshot, "startup");
    }

    @Test
    void testInvalidInitialConfigAbortsBeforeRuntimeRegistration() {
        AutoStopperConfig mockConfig = mock(AutoStopperConfig.class);
        ConfigSnapshot retained = ConfigSnapshot.emptyDefault();
        when(mockConfig.loadConfig()).thenReturn(
                ConfigLoadResult.failure(retained, java.util.List.of("config.yml: invalid YAML")));

        AutoStopperPlugin spyPlugin = spy(plugin);
        doReturn(mockConfig).when(spyPlugin).createConfig();

        spyPlugin.onProxyInitialize(mock(ProxyInitializeEvent.class));

        verify(spyPlugin, never()).createExecutor();
        verify(eventManager, never()).register(any(), any());
        verify(commandManager, never()).register(any(CommandMeta.class), any(AutoStopperCommand.class));
        verify(logger).error(contains("initialization aborted"), contains("invalid YAML"));
    }

    @Test
    void testOnProxyShutdownCoordinatesTeardownOnce() {
        AutoStopperExecutor mockExecutor = mock(AutoStopperExecutor.class);
        AutoStopperConfig mockConfig = mock(AutoStopperConfig.class);
        ActivityTracker mockTracker = mock(ActivityTracker.class);
        ServerLifecycleCoordinator mockCoordinator = mock(ServerLifecycleCoordinator.class);
        OperationalStatusService mockOperationalStatus = mock(OperationalStatusService.class);
        setPrivateField(plugin, "executor", mockExecutor);
        setPrivateField(plugin, "config", mockConfig);
        setPrivateField(plugin, "activityTracker", mockTracker);
        setPrivateField(plugin, "lifecycleCoordinator", mockCoordinator);
        setPrivateField(plugin, "operationalStatus", mockOperationalStatus);
        when(mockConfig.snapshot()).thenReturn(new ConfigSnapshot(300, 7,
                me.criseda.autostopper.config.StopRetrySettings.defaults(), java.util.List.of()));
        when(mockExecutor.shutdown(Duration.ofSeconds(7))).thenReturn(true);

        plugin.onProxyShutdown(new ProxyShutdownEvent());
        plugin.onProxyShutdown(new ProxyShutdownEvent());

        var order = inOrder(mockTracker, mockCoordinator, mockOperationalStatus, mockExecutor);
        order.verify(mockTracker).shutdown();
        order.verify(mockCoordinator).shutdown();
        order.verify(mockOperationalStatus).shutdown();
        order.verify(mockExecutor).shutdown(Duration.ofSeconds(7));
        verifyNoMoreInteractions(mockTracker, mockCoordinator, mockOperationalStatus, mockExecutor);
        verify(logger).info(contains("shutdown completed"), eq(7));
    }

    @Test
    void testCreateConfig() {
        // Execute
        AutoStopperConfig createdConfig = plugin.createConfig();
        
        // Verify
        assertNotNull(createdConfig, "Created config should not be null");
        
        // The config should be initialized with the plugin's data directory and logger
        assertEquals(tempDir, getPrivateField(createdConfig, "dataDirectory"));
        assertEquals(logger, getPrivateField(createdConfig, "logger"));
    }
    
    @Test
    void createdConfigUsesVelocitysSpellingOfServerNames() throws Exception {
        com.velocitypowered.api.proxy.server.RegisteredServer registered =
                mock(com.velocitypowered.api.proxy.server.RegisteredServer.class);
        when(registered.getServerInfo()).thenReturn(new com.velocitypowered.api.proxy.server.ServerInfo(
                "Survival", java.net.InetSocketAddress.createUnresolved("survival", 25565)));
        when(server.getServer(anyString())).thenAnswer(invocation ->
                "survival".equalsIgnoreCase(invocation.getArgument(0))
                        ? java.util.Optional.of(registered) : java.util.Optional.empty());
        java.nio.file.Files.writeString(tempDir.resolve("config.yml"),
                "monitored_servers:\n  - server_name: survival\n    container_name: survival-server\n");

        assertEquals(java.util.List.of("Survival"), plugin.createConfig().loadConfig().snapshot().serverNames());
    }

    @Test
    void testCreateServerManager() {
        // Prepare
        AutoStopperExecutor executor = new AutoStopperExecutor();
        try {
            // Execute
            ServerManager createdServerManager = plugin.createServerManager(config, executor);

            // Verify
            assertNotNull(createdServerManager, "Created server manager should not be null");
            assertEquals(server, getPrivateField(createdServerManager, "server"));
            assertEquals(logger, getPrivateField(createdServerManager, "logger"));
            assertEquals(config, getPrivateField(createdServerManager, "config"));
            assertEquals(executor, getPrivateField(createdServerManager, "executor"));
        } finally {
            executor.shutdown();
        }
    }
    
    @Test
    void testCreateActivityTracker() {
        // Prepare - important to set up configuration for activity tracker initialization
        ConfigSnapshot snapshot = new ConfigSnapshot(300,
                java.util.List.of(new ServerMapping("test-server", "test-container")));
        when(config.snapshot()).thenReturn(snapshot);
        
        AutoStopperExecutor executor = new AutoStopperExecutor();
        try {
            ActivityTracker createdActivityTracker = plugin.createActivityTracker(
                    config, serverManager, executor, lifecycleCoordinator, mock(LifecycleTelemetry.class));

            // Verify
            assertNotNull(createdActivityTracker, "Created activity tracker should not be null");
            assertEquals(server, getPrivateField(createdActivityTracker, "server"));
            assertEquals(logger, getPrivateField(createdActivityTracker, "logger"));
            assertEquals(config, getPrivateField(createdActivityTracker, "config"));
            assertEquals(serverManager, getPrivateField(createdActivityTracker, "serverManager"));
            assertEquals(executor, getPrivateField(createdActivityTracker, "executor"));
            assertEquals(lifecycleCoordinator, getPrivateField(createdActivityTracker, "lifecycleCoordinator"));
        } finally {
            executor.shutdown();
        }
    }

    // Helper method to set private fields for testing
    private void setPrivateField(Object target, String fieldName, Object value) {
        try {
            java.lang.reflect.Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException("Failed to set field: " + fieldName, e);
        }
    }
    
    // Helper method to get private field values for testing
    private <T> T getPrivateField(Object target, String fieldName) {
        try {
            java.lang.reflect.Field field = getFieldFromClassHierarchy(target.getClass(), fieldName);
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            T value = (T) field.get(target);
            return value;
        } catch (Exception e) {
            throw new RuntimeException("Failed to get field: " + fieldName, e);
        }
    }
    
    // Helper method to find a field in the class hierarchy
    private java.lang.reflect.Field getFieldFromClassHierarchy(Class<?> clazz, String fieldName) throws NoSuchFieldException {
        try {
            return clazz.getDeclaredField(fieldName);
        } catch (NoSuchFieldException e) {
            Class<?> superClass = clazz.getSuperclass();
            if (superClass == null) {
                throw e;
            }
            return getFieldFromClassHierarchy(superClass, fieldName);
        }
    }
}
