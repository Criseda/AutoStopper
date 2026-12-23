package me.criseda.autostopper.readiness;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SocketMinecraftStatusProbeTest {
    private final SocketMinecraftStatusProbe probe = new SocketMinecraftStatusProbe();

    @Test
    void acceptsAValidMinecraftStatusResponse() throws Exception {
        ExecutorService responderExecutor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0)) {
            Future<?> responder = responderExecutor.submit(() -> respondWithStatus(server));

            MinecraftStatusProbe.ProbeResult result = probe.probe(
                    "127.0.0.1",
                    server.getLocalPort(),
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(2));

            assertEquals(MinecraftStatusProbe.Outcome.READY, result.outcome());
            responder.get(2, TimeUnit.SECONDS);
        } finally {
            shutdown(responderExecutor);
        }
    }

    @Test
    void nameLookupIsBoundByTheConnectAndAttemptDeadlines() {
        AtomicReference<Duration> limit = new AtomicReference<>();
        SocketMinecraftStatusProbe slowDns = new SocketMinecraftStatusProbe((host, timeout) -> {
            limit.set(timeout);
            throw new TimeoutException("lookup of " + host);
        });

        assertEquals(MinecraftStatusProbe.Outcome.TIMED_OUT, slowDns.probe("slow.example", 25565,
                Duration.ofMillis(300), Duration.ofSeconds(5), Duration.ofSeconds(5)).outcome());
        assertTrue(limit.get().toMillis() <= 300, "connect_timeout_millis covers the lookup");

        slowDns.probe("slow.example", 25565, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(200));
        assertTrue(limit.get().toMillis() <= 200, "the attempt deadline covers the lookup");
    }

    @Test
    void unreachableTargetFailsWithinConnectDeadline() throws Exception {
        int port;
        try (ServerSocket server = new ServerSocket(0)) {
            port = server.getLocalPort();
        }

        long started = System.nanoTime();
        MinecraftStatusProbe.ProbeResult result = probe.probe(
                "127.0.0.1",
                port,
                Duration.ofMillis(100),
                Duration.ofMillis(100),
                Duration.ofMillis(200));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals(MinecraftStatusProbe.Outcome.UNREACHABLE, result.outcome());
        assertTrue(elapsedMillis < 1_000, "connect timeout must remain bounded");
    }

    @Test
    void silentTargetFailsWithinReadDeadline() throws Exception {
        ExecutorService responderExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch releaseResponder = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            Future<?> responder = responderExecutor.submit(() -> acceptSilently(server, releaseResponder));

            long started = System.nanoTime();
            MinecraftStatusProbe.ProbeResult result = probe.probe(
                    "127.0.0.1",
                    server.getLocalPort(),
                    Duration.ofMillis(100),
                    Duration.ofMillis(100),
                    Duration.ofMillis(250));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertEquals(MinecraftStatusProbe.Outcome.TIMED_OUT, result.outcome());
            assertTrue(elapsedMillis < 1_000, "read timeout must remain bounded");
            releaseResponder.countDown();
            responder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseResponder.countDown();
            shutdown(responderExecutor);
        }
    }

    /** One byte per read keeps every single read inside the timeout, so only a whole-response deadline ends it. */
    @Test
    void trickledResponseCannotOutliveTheReadDeadline() throws Exception {
        ExecutorService responderExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch releaseResponder = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            Future<?> responder = responderExecutor.submit(() -> trickle(server, releaseResponder));

            MinecraftStatusProbe.ProbeResult result = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> probe.probe(
                            "127.0.0.1",
                            server.getLocalPort(),
                            Duration.ofSeconds(1),
                            Duration.ofMillis(300),
                            Duration.ofSeconds(30)));

            assertEquals(MinecraftStatusProbe.Outcome.TIMED_OUT, result.outcome());
            releaseResponder.countDown();
            responder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseResponder.countDown();
            shutdown(responderExecutor);
        }
    }

    @Test
    void trickledResponseCannotOutliveTheAttemptDeadline() throws Exception {
        ExecutorService responderExecutor = Executors.newSingleThreadExecutor();
        CountDownLatch releaseResponder = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            Future<?> responder = responderExecutor.submit(() -> trickle(server, releaseResponder));

            MinecraftStatusProbe.ProbeResult result = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> probe.probe(
                            "127.0.0.1",
                            server.getLocalPort(),
                            Duration.ofSeconds(1),
                            Duration.ofSeconds(30),
                            Duration.ofMillis(300)));

            assertEquals(MinecraftStatusProbe.Outcome.TIMED_OUT, result.outcome());
            releaseResponder.countDown();
            responder.get(5, TimeUnit.SECONDS);
        } finally {
            releaseResponder.countDown();
            shutdown(responderExecutor);
        }
    }

    /** Announces a large status packet, then sends it one byte every 20ms until released or hung up on. */
    private void trickle(ServerSocket server, CountDownLatch releaseResponder) {
        try {
            server.setSoTimeout(1_000);
            try (Socket socket = server.accept()) {
                DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                writeVarInt(output, 1_000_000);
                while (!releaseResponder.await(20, TimeUnit.MILLISECONDS)) {
                    output.writeByte(0);
                }
            }
        } catch (SocketTimeoutException noConnection) {
            // No connection arrived; nothing to trickle to.
        } catch (IOException hungUp) {
            // The probe closed the connection, as it should.
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    private void respondWithStatus(ServerSocket server) {
        try (Socket socket = server.accept()) {
            readPacket(socket.getInputStream());
            readPacket(socket.getInputStream());
            byte[] json = "{\"version\":{\"name\":\"test\",\"protocol\":0}}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
            DataOutputStream payload = new DataOutputStream(payloadBytes);
            writeVarInt(payload, 0);
            writeVarInt(payload, json.length);
            payload.write(json);

            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            writeVarInt(output, payloadBytes.size());
            output.write(payloadBytes.toByteArray());
            output.flush();
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    private void readPacket(InputStream input) throws Exception {
        int length = readVarInt(input);
        if (input.readNBytes(length).length != length) {
            throw new EOFException("truncated fixture request");
        }
    }

    private int readVarInt(InputStream input) throws Exception {
        int value = 0;
        for (int position = 0; position < 35; position += 7) {
            int current = input.read();
            if (current == -1) {
                throw new EOFException("truncated fixture VarInt");
            }
            value |= (current & 0x7f) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
        }
        throw new IllegalArgumentException("fixture VarInt is too long");
    }

    private void acceptSilently(ServerSocket server, CountDownLatch releaseResponder) {
        try {
            // On a loaded runner the probe's short connect deadline can expire before any connection
            // is queued. The probe still reports TIMED_OUT, so the fixture must not wait forever.
            server.setSoTimeout(1_000);
            try (Socket ignored = server.accept()) {
                if (!releaseResponder.await(2, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("silent fixture was not released");
                }
            }
        } catch (SocketTimeoutException noConnection) {
            // No connection arrived; nothing to hold open.
        } catch (Exception error) {
            throw new RuntimeException(error);
        }
    }

    private void shutdown(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
            throw new IllegalStateException("fixture executor did not terminate");
        }
    }

    private void writeVarInt(DataOutputStream output, int value) throws Exception {
        do {
            int current = value & 0x7f;
            value >>>= 7;
            if (value != 0) {
                current |= 0x80;
            }
            output.writeByte(current);
        } while (value != 0);
    }
}
