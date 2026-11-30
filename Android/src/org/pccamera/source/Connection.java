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
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class Connection implements AutoCloseable {
    private static final int PORT = 49213;
    private final String address;
    private final String code;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean previewQueued = new AtomicBoolean();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Socket socket = new Socket();
    private volatile DataOutputStream output;
    private volatile SSLSocket tls;
    private long nextPreview;

    interface Listener {
        void connected(Connection connection);
        void requestPhoto(Connection connection, int request);
        void disconnected(Connection connection, String message);
    }

    Connection(String address, String code, Listener listener) {
        this.address = address;
        this.code = code;
        this.listener = listener;
    }

    void start() {
        new Thread(this::run, "pc-camera-network").start();
    }

    private void run() {
        String message = "连接已断开。";
        boolean paired = false;
        try {
            byte[] fingerprint = new byte[8];
            for (int i = 0; i < fingerprint.length; i++)
                fingerprint[i] = (byte) Integer.parseInt(code.substring(i * 2, i * 2 + 2), 16);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new PinnedServer(fingerprint)}, null);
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
            send.write(("PCC1" + code.substring(16)).getBytes(StandardCharsets.US_ASCII));
            send.flush();
            if (receive.readUnsignedByte() != 1) throw new IOException("Pairing refused");
            ssl.setSoTimeout(0);
            output = send;
            paired = true;
            listener.connected(this);
            while (!closed.get()) {
                int id = receive.readInt();
                if (id <= 0) throw new IOException("Invalid command");
                listener.requestPhoto(this, id);
            }
        } catch (Exception error) {
            if (!paired) message = "连接失败。请核对地址、配对码和 Windows 专用网络防火墙设置。";
        } finally {
            fail(message);
        }
    }

    boolean reservePreview() {
        long now = SystemClock.elapsedRealtime();
        if (closed.get() || now < nextPreview || !previewQueued.compareAndSet(false, true)) return false;
        nextPreview = now + 85;
        return true;
    }

    void cancelPreview() { previewQueued.set(false); }

    void preview(int turn, byte[] jpeg) { send(1, 0, turn, jpeg); }

    void photo(int request, int turn, byte[] jpeg) { send(2, request, turn, jpeg); }

    void photoError(int request) { send(3, request, 0, new byte[0]); }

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
                    fail("传输中断，请重新配对。");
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
        private final byte[] fingerprint;
        PinnedServer(byte[] fingerprint) { this.fingerprint = fingerprint; }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length != 1) throw new CertificateException("Missing pairing certificate");
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                if (!MessageDigest.isEqual(fingerprint, Arrays.copyOf(digest, fingerprint.length)))
                    throw new CertificateException("Pairing code mismatch");
            } catch (java.security.NoSuchAlgorithmException error) {
                throw new CertificateException(error);
            }
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Client trust is unsupported");
        }

        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
