package com.jyoka.modelmesh.redis;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A small Redis client written for this project: the RESP2 protocol over a
 * pool of plain sockets, so the gateway needs no extra dependency. It supports
 * exactly what the gateway uses (GET, SET, EVAL, DBSIZE, PING and the like).
 *
 * Replies are returned as: String (simple strings), Long (integers),
 * byte[] (bulk strings), List (arrays) or null (nil). An error reply or a
 * broken connection throws RedisException; a broken connection is discarded
 * and never goes back into the pool.
 */
public class RedisClient implements AutoCloseable {

    private static final class Conn {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Conn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 8192);
            this.out = socket.getOutputStream();
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // nothing to do
            }
        }
    }

    private final String host;
    private final int port;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxConnections;
    private final BlockingQueue<Conn> idle;
    private final AtomicInteger open = new AtomicInteger();
    private volatile boolean closed;

    public RedisClient(String host, int port) {
        this(host, port, 500, 1000, 16);
    }

    public RedisClient(String host, int port, int connectTimeoutMs, int readTimeoutMs, int maxConnections) {
        this.host = host;
        this.port = port;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxConnections = Math.max(1, maxConnections);
        this.idle = new ArrayBlockingQueue<>(this.maxConnections);
    }

    /** Sends one command, e.g. command("SET", "k", "v", "PX", "1000"), and returns the reply. */
    public Object command(String... args) {
        byte[][] encoded = new byte[args.length][];
        for (int i = 0; i < args.length; i++) {
            encoded[i] = args[i].getBytes(StandardCharsets.UTF_8);
        }
        return command(encoded);
    }

    /** Same, with binary-safe arguments. */
    public Object command(byte[]... args) {
        Conn conn = borrow();
        boolean healthy = false;
        try {
            write(conn.out, args);
            Object reply = read(conn.in);
            healthy = true;
            return reply;
        } catch (IOException e) {
            throw new RedisException("redis " + host + ":" + port + " " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
        } finally {
            release(conn, healthy);
        }
    }

    public boolean ping() {
        return "PONG".equals(command("PING"));
    }

    private Conn borrow() {
        if (closed) {
            throw new RedisException("redis client is closed");
        }
        Conn conn = idle.poll();
        if (conn != null) {
            return conn;
        }
        if (open.incrementAndGet() <= maxConnections) {
            try {
                Socket socket = new Socket();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(readTimeoutMs);
                socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                return new Conn(socket);
            } catch (IOException e) {
                open.decrementAndGet();
                throw new RedisException("cannot connect to redis " + host + ":" + port + ": " + e.getMessage(), e);
            }
        }
        open.decrementAndGet();
        try {
            conn = idle.poll(readTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisException("interrupted waiting for a redis connection");
        }
        if (conn == null) {
            throw new RedisException("no free redis connection");
        }
        return conn;
    }

    private void release(Conn conn, boolean healthy) {
        if (healthy && !closed && idle.offer(conn)) {
            return;
        }
        conn.close();
        open.decrementAndGet();
    }

    // ---- RESP2 ----

    private static void write(OutputStream out, byte[][] args) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        buf.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (byte[] arg : args) {
            buf.write(("$" + arg.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            buf.write(arg);
            buf.write('\r');
            buf.write('\n');
        }
        out.write(buf.toByteArray());
        out.flush();
    }

    static Object read(InputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            throw new IOException("connection closed by redis");
        }
        switch (type) {
            case '+':
                return readLine(in);
            case '-':
                throw new RedisException("redis error: " + readLine(in));
            case ':':
                return Long.parseLong(readLine(in));
            case '$': {
                int length = Integer.parseInt(readLine(in));
                if (length < 0) {
                    return null;
                }
                byte[] data = in.readNBytes(length);
                if (data.length != length || in.read() != '\r' || in.read() != '\n') {
                    throw new IOException("truncated bulk reply");
                }
                return data;
            }
            case '*': {
                int count = Integer.parseInt(readLine(in));
                if (count < 0) {
                    return null;
                }
                List<Object> items = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    items.add(read(in));
                }
                return items;
            }
            default:
                throw new IOException("unexpected reply type '" + (char) type + "'");
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\r') {
                if (in.read() != '\n') {
                    throw new IOException("malformed line ending");
                }
                return sb.toString();
            }
            sb.append((char) c);
        }
        throw new IOException("connection closed by redis");
    }

    @Override
    public void close() {
        closed = true;
        Conn conn;
        while ((conn = idle.poll()) != null) {
            conn.close();
            open.decrementAndGet();
        }
    }
}
