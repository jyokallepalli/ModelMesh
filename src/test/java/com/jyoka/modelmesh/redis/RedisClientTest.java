package com.jyoka.modelmesh.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests the RESP protocol handling against a fake server that sends canned replies. No Redis needed. */
class RedisClientTest {

    private ServerSocket server;
    private volatile String reply;
    private final AtomicReference<String> received = new AtomicReference<>();
    private volatile boolean closeAfterReply;

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0);
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    Thread.ofVirtual().start(() -> serve(socket));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    private void serve(Socket socket) {
        try (socket) {
            byte[] buf = new byte[4096];
            while (true) {
                int n = socket.getInputStream().read(buf);
                if (n < 0) {
                    return;
                }
                received.set(new String(buf, 0, n, StandardCharsets.UTF_8));
                socket.getOutputStream().write(reply.getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                if (closeAfterReply) {
                    return;
                }
            }
        } catch (IOException ignored) {
            // client went away
        }
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    private RedisClient client() {
        return new RedisClient("localhost", server.getLocalPort(), 500, 500, 2);
    }

    @Test
    void sendsCommandsInRespFormat() {
        reply = "+OK\r\n";
        try (RedisClient client = client()) {
            client.command("SET", "k", "vä");

            assertThat(received.get()).isEqualTo("*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$3\r\nvä\r\n");
        }
    }

    @Test
    void readsSimpleStringsIntegersAndNil() {
        try (RedisClient client = client()) {
            reply = "+PONG\r\n";
            assertThat(client.command("PING")).isEqualTo("PONG");
            reply = ":42\r\n";
            assertThat(client.command("DBSIZE")).isEqualTo(42L);
            reply = "$-1\r\n";
            assertThat(client.command("GET", "x")).isNull();
        }
    }

    @Test
    void readsBulkStringsIncludingNewlinesAndEmpty() {
        try (RedisClient client = client()) {
            reply = "$5\r\na\r\nb!\r\n";
            assertThat(new String((byte[]) client.command("GET", "x"), StandardCharsets.UTF_8)).isEqualTo("a\r\nb!");
            reply = "$0\r\n\r\n";
            assertThat((byte[]) client.command("GET", "x")).isEmpty();
        }
    }

    @Test
    void readsArrays() {
        reply = "*2\r\n:1\r\n:1000\r\n";
        try (RedisClient client = client()) {
            Object result = client.command("EVAL", "s", "0");

            assertThat((List<?>) result).isEqualTo(List.of(1L, 1000L));
        }
    }

    @Test
    void anErrorReplyBecomesARedisException() {
        reply = "-ERR unknown command\r\n";
        try (RedisClient client = client()) {
            assertThatThrownBy(() -> client.command("NOPE")).isInstanceOf(RedisException.class)
                    .hasMessageContaining("unknown command");
        }
    }

    @Test
    void aConnectionClosedMidReplyIsDiscardedAndTheNextCallReconnects() {
        try (RedisClient client = client()) {
            reply = "$10\r\nabc"; // promises 10 bytes, sends 3, then the server hangs up
            closeAfterReply = true;
            assertThatThrownBy(() -> client.command("GET", "x")).isInstanceOf(RedisException.class);

            reply = "+PONG\r\n";
            closeAfterReply = false;
            assertThat(client.command("PING")).isEqualTo("PONG");
        }
    }

    @Test
    void anUnreachableServerIsARedisException() throws IOException {
        int port = server.getLocalPort();
        server.close();
        try (RedisClient client = new RedisClient("localhost", port, 200, 200, 2)) {
            assertThatThrownBy(client::ping).isInstanceOf(RedisException.class);
        }
    }
}
