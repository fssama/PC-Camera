package org.pccamera.source;

import android.os.SystemClock;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class Connection implements AutoCloseable {
    private static final int PORT = 49213;
    private static final long FRAME_INTERVAL_NS = 1_000_000_000L / 30;
    private static final long FRAME_TOLERANCE_NS = 4_000_000L;
    private final String address;
    private final Fingerprints fingerprints;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean previewQueued = new AtomicBoolean();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Socket socket = new Socket();
    private volatile DataOutputStream output;
    private volatile SSLSocket tls;
    private long nextPreview;

    interface Listener {
        void waitingForApproval(Connection connection);
        void connected(Connection connection);
        void requestPhoto(Connection connection, int request);
        void selectLens(Connection connection, int index);
        void disconnected(Connection connection, String message);
    }

    interface Fingerprints {
        String read(String address);
        void remember(String address, String fingerprint);
    }

    Connection(String address, Fingerprints fingerprints, Listener listener) {
        this.address = address;
        this.fingerprints = fingerprints;
        this.listener = listener;
    }

    void start() {
        new Thread(this::run, "pc-camera-network").start();
    }

    private void run() {
        String message = "连接已断开。";
        boolean connected = false;
        PinnedServer server = new PinnedServer(fingerprints.read(address));
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{server}, null);
            socket.connect(new InetSocketAddress(InetAddress.getByName(address), PORT), 4000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            SSLSocket ssl = (SSLSocket) context.getSocketFactory().createSocket(socket, address, PORT, true);
            tls = ssl;
            String[] allowed = Arrays.stream(ssl.getSupportedProtocols())
                .filter(value -> value.equals("TLSv1.2") || value.equals("TLSv1.3")).toArray(String[]::new);
            ssl.setEnabledProtocols(allowed);
            ssl.setSoTimeout(5000);
            ssl.startHandshake();

            DataOutputStream send = new DataOutputStream(new BufferedOutputStream(ssl.getOutputStream()));
            DataInputStream receive = new DataInputStream(new BufferedInputStream(ssl.getInputStream()));
            send.write("PCC2".getBytes(StandardCharsets.US_ASCII));
            send.flush();
            if (receive.readUnsignedByte() != 0) throw new IOException("Protocol mismatch");
            listener.waitingForApproval(this);
            ssl.setSoTimeout(30_000);
            int response = receive.readUnsignedByte();
            if (response != 1) {
                message = "电脑拒绝了连接，或确认已超时。";
                return;
            }
            if (server.presented == null) throw new IOException("Missing server fingerprint");
            fingerprints.remember(address, server.presented);
            ssl.setSoTimeout(0);
            output = send;
            connected = true;
            listener.connected(this);
            while (!closed.get()) {
                int id = receive.readInt();
                if (id > 0) listener.requestPhoto(this, id);
                else if (id >= -64 && id < 0) listener.selectLens(this, -id - 1);
                else throw new IOException("Invalid command");
            }
        } catch (Exception error) {
            if (server.changed) message = "这台电脑的身份已变更。确认地址无误后可点击「重置信任」。";
            else if (!connected) message = "连接失败。请核对电脑地址，确认两端都是新版，并检查专用网络防火墙。";
        } finally {
            fail(message);
        }
    }

    boolean reservePreview() {
        long now = SystemClock.elapsedRealtimeNanos();
        if (closed.get() || now + FRAME_TOLERANCE_NS < nextPreview ||
            !previewQueued.compareAndSet(false, true)) return false;
        nextPreview = Math.max(nextPreview, now - FRAME_TOLERANCE_NS) + FRAME_INTERVAL_NS;
        return true;
    }

    void cancelPreview() { previewQueued.set(false); }

    void preview(int turn, byte[] jpeg) { send(1, 0, turn, jpeg); }

    void photo(int request, int turn, byte[] jpeg) { send(2, request, turn, jpeg); }

    void photoError(int request) { send(3, request, 0, new byte[0]); }

    void lensList(List<String> labels) {
        StringBuilder text = new StringBuilder();
        for (String label : labels) {
            if (text.length() != 0) text.append('\n');
            text.append(label);
        }
        if (!labels.isEmpty()) send(4, labels.size(), 0, text.toString().getBytes(StandardCharsets.UTF_8));
    }

    void activeLens(int index) { send(5, index + 1, 0, new byte[0]); }

    private void send(int type, int request, int turn, byte[] bytes) {
        if (closed.get()) return;
        try {
            writer.execute(() -> {
                try {
                    DataOutputStream stream = output;
                    if (stream == null) throw new IOException("Disconnected");
                    stream.writeByte(type);
                    stream.writeInt(request);
                    stream.writeByte(turn);
                    stream.writeInt(bytes.length);
                    stream.write(bytes);
                    stream.flush();
                } catch (IOException error) {
                    fail("传输中断，请重新连接。");
                } finally {
                    if (type == 1) cancelPreview();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    private void fail(String message) {
        if (finish()) listener.disconnected(this, message);
    }

    private boolean finish() {
        if (!closed.compareAndSet(false, true)) return false;
        try { socket.close(); } catch (IOException ignored) { }
        if (tls != null) try { tls.close(); } catch (IOException ignored) { }
        writer.shutdownNow();
        return true;
    }

    @Override public void close() { finish(); }

    private static final class PinnedServer implements X509TrustManager {
        private final String expected;
        String presented;
        boolean changed;
        PinnedServer(String expected) { this.expected = expected; }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length != 1) throw new CertificateException("Missing server certificate");
            try {
                chain[0].checkValidity();
                chain[0].verify(chain[0].getPublicKey());
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                char[] hex = "0123456789abcdef".toCharArray();
                char[] fingerprint = new char[digest.length * 2];
                for (int i = 0; i < digest.length; i++) {
                    fingerprint[2 * i] = hex[(digest[i] & 255) >>> 4];
                    fingerprint[2 * i + 1] = hex[digest[i] & 15];
                }
                presented = new String(fingerprint);
                if (expected != null && !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    presented.getBytes(StandardCharsets.US_ASCII))) {
                    changed = true;
                    throw new CertificateException("Unknown server certificate");
                }
            } catch (GeneralSecurityException error) {
                throw new CertificateException(error);
            }
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Client trust is unsupported");
        }

        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
