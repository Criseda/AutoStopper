package me.criseda.autostopper.readiness;

import me.criseda.autostopper.net.HostResolver;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

public final class SocketMinecraftStatusProbe implements MinecraftStatusProbe {
    private static final int MAX_PACKET_BYTES = 1_048_576;

    private final HostResolver resolver;

    public SocketMinecraftStatusProbe() {
        this(HostResolver.system());
    }

    SocketMinecraftStatusProbe(HostResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    public ProbeResult probe(String host, int port, Duration connectTimeout, Duration readTimeout,
            Duration attemptTimeout) {
        long deadline = saturatedAdd(System.nanoTime(), attemptTimeout.toNanos());
        try (Socket socket = new Socket()) {
            // The connect deadline covers the name lookup, which would otherwise block for as long as DNS does.
            long connectDeadline = Math.min(deadline, saturatedAdd(System.nanoTime(), connectTimeout.toNanos()));
            InetAddress address = resolver.resolve(host, Duration.ofMillis(remainingMillis(connectDeadline)));
            socket.connect(new InetSocketAddress(address, port), remainingMillis(connectDeadline));
            writeStatusRequest(socket.getOutputStream(), host, port);
            long readDeadline = Math.min(deadline, saturatedAdd(System.nanoTime(), readTimeout.toNanos()));
            readStatusResponse(new DeadlineInputStream(socket, readDeadline));
            return new ProbeResult(Outcome.READY);
        } catch (SocketTimeoutException | TimeoutException error) {
            return new ProbeResult(Outcome.TIMED_OUT);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new ProbeResult(Outcome.FAILED);
        } catch (ConnectException | NoRouteToHostException | UnknownHostException error) {
            return new ProbeResult(Outcome.UNREACHABLE);
        } catch (ProtocolException error) {
            return new ProbeResult(Outcome.INVALID_RESPONSE);
        } catch (IOException error) {
            return new ProbeResult(Outcome.UNREACHABLE);
        } catch (RuntimeException error) {
            return new ProbeResult(Outcome.FAILED);
        }
    }

    private void writeStatusRequest(OutputStream output, String host, int port) throws IOException {
        ByteArrayOutputStream handshakeBytes = new ByteArrayOutputStream();
        try (DataOutputStream handshake = new DataOutputStream(handshakeBytes)) {
            writeVarInt(handshake, 0);
            writeVarInt(handshake, 0);
            writeString(handshake, host);
            handshake.writeShort(port);
            writeVarInt(handshake, 1);
        }

        DataOutputStream packets = new DataOutputStream(output);
        writeVarInt(packets, handshakeBytes.size());
        packets.write(handshakeBytes.toByteArray());
        writeVarInt(packets, 1);
        writeVarInt(packets, 0);
        packets.flush();
    }

    private void readStatusResponse(InputStream input) throws IOException {
        int packetLength = readVarInt(input);
        if (packetLength < 2 || packetLength > MAX_PACKET_BYTES) {
            throw new ProtocolException("invalid status packet length");
        }
        byte[] packet = input.readNBytes(packetLength);
        if (packet.length != packetLength) {
            throw new EOFException("truncated status response");
        }

        ByteArrayInputStream payload = new ByteArrayInputStream(packet);
        if (readVarInt(payload) != 0) {
            throw new ProtocolException("unexpected status packet id");
        }
        int jsonLength = readVarInt(payload);
        if (jsonLength <= 1 || jsonLength > payload.available()) {
            throw new ProtocolException("invalid status response length");
        }
        String json = new String(payload.readNBytes(jsonLength), StandardCharsets.UTF_8).trim();
        if (!json.startsWith("{") || !json.endsWith("}")) {
            throw new ProtocolException("invalid status response payload");
        }
    }

    private void writeString(DataOutputStream output, String value) throws IOException {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(output, encoded.length);
        output.write(encoded);
    }

    private void writeVarInt(DataOutputStream output, int value) throws IOException {
        do {
            int current = value & 0x7f;
            value >>>= 7;
            if (value != 0) {
                current |= 0x80;
            }
            output.writeByte(current);
        } while (value != 0);
    }

    private int readVarInt(InputStream input) throws IOException {
        int value = 0;
        for (int position = 0; position < 35; position += 7) {
            int current = input.read();
            if (current == -1) {
                throw new EOFException("truncated VarInt");
            }
            value |= (current & 0x7f) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
        }
        throw new ProtocolException("VarInt is too long");
    }

    private static int remainingMillis(long deadline) throws SocketTimeoutException {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            throw new SocketTimeoutException("readiness attempt deadline expired");
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, Duration.ofNanos(remainingNanos).toMillis()));
    }

    private long saturatedAdd(long left, long right) {
        long result = left + right;
        if (((left ^ result) & (right ^ result)) < 0) {
            return Long.MAX_VALUE;
        }
        return result;
    }

    /**
     * Bounds the whole response rather than each read. A socket timeout restarts with every byte, so a
     * backend that trickles its response could otherwise hold the calling worker almost indefinitely.
     */
    private static final class DeadlineInputStream extends InputStream {
        private final Socket socket;
        private final InputStream input;
        private final long deadline;

        private DeadlineInputStream(Socket socket, long deadline) throws IOException {
            this.socket = socket;
            this.input = socket.getInputStream();
            this.deadline = deadline;
        }

        @Override
        public int read() throws IOException {
            socket.setSoTimeout(remainingMillis(deadline));
            return input.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            socket.setSoTimeout(remainingMillis(deadline));
            return input.read(buffer, offset, length);
        }
    }

    private static final class ProtocolException extends IOException {
        private ProtocolException(String message) {
            super(message);
        }
    }
}
