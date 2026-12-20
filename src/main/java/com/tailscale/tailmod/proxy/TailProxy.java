package com.tailscale.tailmod.proxy;

import com.tailscale.tailmod.tailscale.LibTailscale;
import com.tailscale.tailmod.tailscale.TailscaleNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class TailProxy implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("tailmod");
    public static final int LOCAL_PORT = 25566;
    private static final int BUF_SIZE  = 65536;

    private record Target(String ip, int port) {}

    private final TailscaleNode node;
    private final AtomicReference<Target> pendingTarget = new AtomicReference<>();

    private ServerSocket serverSocket;

    public TailProxy(TailscaleNode node) { this.node = node; }

    public void start() throws IOException {
        serverSocket = new ServerSocket(LOCAL_PORT, 16, InetAddress.getLoopbackAddress());
        serverSocket.setReuseAddress(true);
        Thread.ofPlatform().daemon(true).name("TailProxy-accept").start(this::acceptLoop);
        LOGGER.info("[tailmod] Proxy listening on 127.0.0.1:{}", LOCAL_PORT);
    }

    public void setTarget(String peerIp, int port) {
        pendingTarget.set(new Target(peerIp, port));
    }

    @Override
    public void close() {
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket client = serverSocket.accept();
                Target t = pendingTarget.getAndSet(null);
                if (t == null) {
                    client.close();
                    continue;
                }
                client.setTcpNoDelay(true);
                Thread.ofPlatform().daemon(true).name("TailProxy-bridge").start(() -> bridge(client, t));
            } catch (IOException e) {
                if (!serverSocket.isClosed()) LOGGER.warn("[tailmod] accept error", e);
            }
        }
    }

    private void bridge(Socket client, Target t) {
        long conn = 0;
        final AtomicBoolean closing = new AtomicBoolean(false);
        final AtomicBoolean tsClosed = new AtomicBoolean(false);

        try {
            conn = node.dial(t.ip(), t.port());
            if (conn == 0) {
                LOGGER.warn("[tailmod] Dial returned 0 for {}:{}", t.ip(), t.port());
                return;
            }
            final long tsConn = conn;

            Runnable shutdownBoth = () -> {
                closing.set(true);
                if (tsClosed.compareAndSet(false, true)) {
                    LibTailscale.INSTANCE.TailscaleConnClose(tsConn);
                }
                try { client.close(); } catch (IOException ignored) {}
            };

            Thread mcToTs = Thread.ofPlatform().daemon(true).name("TailProxy-mc2ts").start(() -> {
                byte[] buf = new byte[BUF_SIZE];
                try {
                    InputStream in = client.getInputStream();
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        int written = LibTailscale.INSTANCE.TailscaleConnWrite(tsConn, buf, n);
                        if (written < 0) {
                            if (!closing.get()) {
                                LOGGER.warn("[tailmod] TailscaleConnWrite failed for {}:{}", t.ip(), t.port());
                            }
                            break;
                        }
                    }
                } catch (IOException e) {
                    if (!closing.get()) {
                        LOGGER.debug("[tailmod] mc->ts read ended for {}:{} ({})", t.ip(), t.port(), e.getMessage());
                    }
                } finally {
                    shutdownBoth.run();
                }
            });

            byte[] buf = new byte[BUF_SIZE];
            OutputStream out = client.getOutputStream();
            while (true) {
                int n = LibTailscale.INSTANCE.TailscaleConnRead(tsConn, buf, buf.length);
                if (n == 0) break;
                if (n < 0) {
                    if (!closing.get()) {
                        LOGGER.warn("[tailmod] TailscaleConnRead failed for {}:{}", t.ip(), t.port());
                    }
                    break;
                }
                out.write(buf, 0, n);
                out.flush();
            }

            shutdownBoth.run();
            mcToTs.join(1000);
        } catch (Exception e) {
            if (!closing.get()) {
                LOGGER.warn("[tailmod] Bridge error for {}:{}", t.ip(), t.port(), e);
            }
        } finally {
            closing.set(true);
            if (conn != 0 && tsClosed.compareAndSet(false, true)) {
                LibTailscale.INSTANCE.TailscaleConnClose(conn);
            }
            try { client.close(); } catch (IOException ignored) {}
        }
    }
}
