package me.criseda.autostopper.listeners;

import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import me.criseda.autostopper.config.ServerMapping;
import me.criseda.autostopper.lifecycle.ConnectionOutcome;
import me.criseda.autostopper.lifecycle.ServerLifecycleCoordinator;
import me.criseda.autostopper.server.ActivityTracker;
import me.criseda.autostopper.server.ServerManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ServerPreConnectListenerTest {
    @Mock
    private ServerManager serverManager;

    @Mock
    private ServerLifecycleCoordinator lifecycleCoordinator;

    @Mock
    private ActivityTracker activityTracker;

    @Mock
    private Player player;

    @Mock
    private ServerPreConnectEvent event;

    @Mock
    private RegisteredServer targetServer;

    @Mock
    private ServerInfo serverInfo;

    private ServerPreConnectListener listener;
    private ServerMapping mapping;

    @BeforeEach
    void setUp() {
        listener = new ServerPreConnectListener(serverManager, lifecycleCoordinator, activityTracker);
        mapping = new ServerMapping("testserver", "test-container");

        lenient().when(event.getPlayer()).thenReturn(player);
        lenient().when(event.getResult())
                .thenReturn(ServerPreConnectEvent.ServerResult.allowed(targetServer));
        lenient().when(targetServer.getServerInfo()).thenReturn(serverInfo);
        lenient().when(serverInfo.getName()).thenReturn("testserver");
        lenient().when(lifecycleCoordinator.consumeReconnectPermit(player, "testserver"))
                .thenReturn(false);
        lenient().when(serverManager.getServerMapping("testserver")).thenReturn(Optional.of(mapping));
    }

    @Test
    void monitoredConnectionIsDeniedAndDelegatedWithoutBlocking() {
        CompletableFuture<ConnectionOutcome> outcome = new CompletableFuture<>();
        when(lifecycleCoordinator.requestConnection(player, targetServer, mapping)).thenReturn(outcome);

        listener.onServerPreConnect(event);

        verify(event).setResult(ServerPreConnectEvent.ServerResult.denied());
        verify(lifecycleCoordinator).requestConnection(player, targetServer, mapping);
        verifyNoInteractions(activityTracker);

        outcome.complete(ConnectionOutcome.CONNECTED);
        verify(activityTracker).updateActivity("testserver");
    }

    @Test
    void unsuccessfulObservedConnectionDoesNotRecordActivity() {
        when(lifecycleCoordinator.requestConnection(player, targetServer, mapping))
                .thenReturn(CompletableFuture.completedFuture(ConnectionOutcome.CONNECTION_CANCELLED));

        listener.onServerPreConnect(event);

        verify(event).setResult(ServerPreConnectEvent.ServerResult.denied());
        verifyNoInteractions(activityTracker);
    }

    @Test
    void deniedConnectionFromAnotherPluginIsUntouched() {
        when(event.getResult()).thenReturn(ServerPreConnectEvent.ServerResult.denied());

        listener.onServerPreConnect(event);

        verifyNoInteractions(serverManager, lifecycleCoordinator, activityTracker);
        verify(event, never()).setResult(any());
    }

    @Test
    void denialByAHandlerRegisteredLaterNeverReachesTheLifecycle() throws Exception {
        for (Object gate : List.of(new DefaultOrderGate(), new LateOrderGate())) {
            ServerPreConnectEvent connection = new ServerPreConnectEvent(player, targetServer);

            fireInVelocityOrder(connection, listener, gate);

            assertFalse(connection.getResult().isAllowed());
        }
        verifyNoInteractions(serverManager, lifecycleCoordinator, activityTracker);
    }

    /** Velocity runs handlers by {@link PostOrder}, and in registration order within the same one. */
    private static void fireInVelocityOrder(ServerPreConnectEvent connection, Object... registered)
            throws ReflectiveOperationException {
        record Handler(Object owner, Method method) {
        }
        List<Handler> handlers = new ArrayList<>();
        for (Object owner : registered) {
            for (Method method : owner.getClass().getDeclaredMethods()) {
                if (method.isAnnotationPresent(Subscribe.class)) {
                    handlers.add(new Handler(owner, method));
                }
            }
        }
        handlers.sort(Comparator.comparing(handler -> handler.method().getAnnotation(Subscribe.class).order()));
        for (Handler handler : handlers) {
            handler.method().invoke(handler.owner(), connection);
        }
    }

    /** Another plugin's access rule, at the order {@code @Subscribe} uses when none is given. */
    public static final class DefaultOrderGate {
        @Subscribe
        public void deny(ServerPreConnectEvent connection) {
            connection.setResult(ServerPreConnectEvent.ServerResult.denied());
        }
    }

    public static final class LateOrderGate {
        @Subscribe(order = PostOrder.LATE)
        public void deny(ServerPreConnectEvent connection) {
            connection.setResult(ServerPreConnectEvent.ServerResult.denied());
        }
    }

    @Test
    void unmonitoredTargetKeepsVelocityConnectionSemantics() {
        when(serverManager.getServerMapping("testserver")).thenReturn(Optional.empty());

        listener.onServerPreConnect(event);

        verify(lifecycleCoordinator, never()).requestConnection(any(), any(), any());
        verify(event, never()).setResult(any());
        verifyNoInteractions(activityTracker);
    }

    @Test
    void coordinatorReconnectPermitPassesThroughExactlyOnce() {
        when(lifecycleCoordinator.consumeReconnectPermit(player, "testserver")).thenReturn(true);

        listener.onServerPreConnect(event);

        verify(serverManager, never()).getServerMapping(anyString());
        verify(lifecycleCoordinator, never()).requestConnection(any(), any(), any());
        verify(event, never()).setResult(any());
    }

    @Test
    void finalReroutedTargetIsUsed() {
        RegisteredServer rerouted = mock(RegisteredServer.class);
        ServerInfo reroutedInfo = mock(ServerInfo.class);
        ServerMapping reroutedMapping = new ServerMapping("rerouted", "rerouted-container");
        when(event.getResult()).thenReturn(ServerPreConnectEvent.ServerResult.allowed(rerouted));
        when(rerouted.getServerInfo()).thenReturn(reroutedInfo);
        when(reroutedInfo.getName()).thenReturn("rerouted");
        when(lifecycleCoordinator.consumeReconnectPermit(player, "rerouted")).thenReturn(false);
        when(serverManager.getServerMapping("rerouted")).thenReturn(Optional.of(reroutedMapping));
        when(lifecycleCoordinator.requestConnection(player, rerouted, reroutedMapping))
                .thenReturn(CompletableFuture.completedFuture(ConnectionOutcome.CONNECTED));

        listener.onServerPreConnect(event);

        verify(lifecycleCoordinator).requestConnection(player, rerouted, reroutedMapping);
        verify(activityTracker).updateActivity("rerouted");
    }
}
