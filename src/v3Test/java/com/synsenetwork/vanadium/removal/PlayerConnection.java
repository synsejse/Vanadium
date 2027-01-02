package com.synsenetwork.vanadium.removal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.zip.InflaterInputStream;

/**
 * A player on an unmodified server in offline mode, which only reads a player's files when they log in. Goes through
 * login and configuration with nothing but the JDK, and then does no more than stay connected. The numbers of the
 * packets are those of Minecraft 26.3; a unit test compares them with its protocol.
 */
public final class PlayerConnection implements AutoCloseable {
    static final int INTENTION = 0;

    static final int LOGIN_REFUSED = 0;
    static final int LOGIN_ENCRYPTION = 1;
    static final int LOGIN_FINISHED = 2;
    static final int LOGIN_COMPRESSION = 3;
    static final int HELLO = 0;
    static final int LOGIN_ACKNOWLEDGED = 3;

    static final int CONFIGURATION_DISCONNECT = 2;
    static final int CONFIGURATION_FINISHED = 3;
    static final int CONFIGURATION_KEEP_ALIVE = 4;
    static final int CONFIGURATION_KNOWN_PACKS = 15;
    static final int FINISH_CONFIGURATION = 3;
    static final int ANSWER_CONFIGURATION_KEEP_ALIVE = 4;
    static final int SELECT_KNOWN_PACKS = 7;

    static final int GAME_DISCONNECT = 32;
    static final int GAME_KEEP_ALIVE = 45;
    static final int ANSWER_GAME_KEEP_ALIVE = 28;

    /** In the intention: to log in, not to ask for the server's status. */
    private static final int LOGIN = 2;

    /** Twice as long as the server lets pass without a packet of its own. */
    private static final Duration SILENCE = Duration.ofSeconds(30);

    /** @param body what follows the packet's number */
    private record Packet(int id, DataInputStream body) {
    }

    /** What to send, before it gets its length. */
    private static final class Draft {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream output = new DataOutputStream(this.bytes);

        private Draft(int id) throws IOException {
            this.writeVarInt(id);
        }

        private void writeVarInt(int value) throws IOException {
            int left = value;
            while ((left & ~0x7F) != 0) {
                this.output.writeByte(left & 0x7F | 0x80);
                left >>>= 7;
            }
            this.output.writeByte(left);
        }

        private void writeString(String text) throws IOException {
            byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
            this.writeVarInt(encoded.length);
            this.output.write(encoded);
        }
    }

    private final String name;
    private final Socket socket;
    private final DataInputStream input;

    /** The size from which on packets are compressed, or -1 before the server has said one. */
    private int compressionThreshold = -1;
    private volatile boolean closed;

    private PlayerConnection(String name, int port) throws IOException {
        this.name = name;
        this.socket = new Socket(InetAddress.getLoopbackAddress(), port);
        this.socket.setSoTimeout(Math.toIntExact(SILENCE.toMillis()));
        this.input = new DataInputStream(this.socket.getInputStream());
    }

    /** Returns when the server has all it needs to let the player in. It says so itself once they have joined. */
    public static PlayerConnection join(String name, int port, int protocolVersion) throws IOException {
        PlayerConnection connection = new PlayerConnection(name, port);
        try {
            connection.logIn(port, protocolVersion);
            connection.configure();
        } catch (IOException | RuntimeException e) {
            connection.close();
            throw e;
        }
        Thread.ofPlatform().daemon().name("Player " + name).start(connection::stay);
        return connection;
    }

    private void logIn(int port, int protocolVersion) throws IOException {
        Draft intention = new Draft(INTENTION);
        intention.writeVarInt(protocolVersion);
        intention.writeString("localhost");
        intention.output.writeShort(port);
        intention.writeVarInt(LOGIN);
        this.send(intention);

        UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + this.name).getBytes(StandardCharsets.UTF_8));
        Draft hello = new Draft(HELLO);
        hello.writeString(this.name);
        hello.output.writeLong(id.getMostSignificantBits());
        hello.output.writeLong(id.getLeastSignificantBits());
        this.send(hello);

        while (true) {
            Packet packet = this.receive();
            switch (packet.id()) {
                case LOGIN_COMPRESSION -> this.compressionThreshold = readVarInt(packet.body());
                case LOGIN_FINISHED -> {
                    this.send(new Draft(LOGIN_ACKNOWLEDGED));
                    return;
                }
                case LOGIN_REFUSED -> throw new IOException("the server refused the login of " + this.name);
                case LOGIN_ENCRYPTION -> throw new IOException("the server is not in offline mode");
                default -> throw new IOException("the login has no answer to the packet " + packet.id());
            }
        }
    }

    private void configure() throws IOException {
        while (true) {
            Packet packet = this.receive();
            switch (packet.id()) {
                case CONFIGURATION_KNOWN_PACKS -> {
                    Draft none = new Draft(SELECT_KNOWN_PACKS);
                    none.writeVarInt(0);
                    this.send(none);
                }
                case CONFIGURATION_KEEP_ALIVE -> this.answer(packet, ANSWER_CONFIGURATION_KEEP_ALIVE);
                case CONFIGURATION_FINISHED -> {
                    this.send(new Draft(FINISH_CONFIGURATION));
                    return;
                }
                case CONFIGURATION_DISCONNECT -> throw new IOException("the server sent " + this.name + " away");
                default -> {
                    // Registries and tags, which this player doesn't look at.
                }
            }
        }
    }

    /** Until either side closes the connection. */
    private void stay() {
        try {
            while (true) {
                Packet packet = this.receive();
                if (packet.id() == GAME_KEEP_ALIVE) {
                    this.answer(packet, ANSWER_GAME_KEEP_ALIVE);
                } else if (packet.id() == GAME_DISCONNECT) {
                    throw new IOException("the server sent the player away");
                }
            }
        } catch (IOException e) {
            if (!this.closed) {
                // The next question about the player fails.
                System.out.println(this.name + " lost the connection: " + e);
            }
        }
    }

    private void answer(Packet keepAlive, int id) throws IOException {
        Draft answer = new Draft(id);
        answer.output.writeLong(keepAlive.body().readLong());
        this.send(answer);
    }

    private Packet receive() throws IOException {
        byte[] frame = new byte[readVarInt(this.input)];
        this.input.readFully(frame);
        DataInputStream body = new DataInputStream(new ByteArrayInputStream(frame));
        // Then the size without compression comes first, or 0 for a packet that is too small for it.
        if (this.compressionThreshold >= 0 && readVarInt(body) > 0) {
            body = new DataInputStream(new InflaterInputStream(body));
        }
        return new Packet(readVarInt(body), body);
    }

    /** One thread at a time: the one that joins, and then the one that stays. */
    private void send(Draft draft) throws IOException {
        byte[] body = draft.bytes.toByteArray();
        if (this.compressionThreshold >= 0 && body.length >= this.compressionThreshold) {
            throw new IllegalStateException("a packet of " + body.length + " bytes would have to be compressed");
        }

        boolean mayCompress = this.compressionThreshold >= 0;
        Draft frame = new Draft(mayCompress ? body.length + 1 : body.length);
        if (mayCompress) {
            frame.writeVarInt(0);
        }
        frame.output.write(body);
        this.socket.getOutputStream().write(frame.bytes.toByteArray());
    }

    private static int readVarInt(InputStream input) throws IOException {
        int value = 0;
        for (int shift = 0; shift < Integer.SIZE; shift += 7) {
            int next = input.read();
            if (next < 0) {
                throw new IOException("the connection has ended");
            }
            value |= (next & 0x7F) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("a number of more than five bytes");
    }

    /** Leaves the server. */
    @Override
    public void close() throws IOException {
        this.closed = true;
        this.socket.close();
    }
}
