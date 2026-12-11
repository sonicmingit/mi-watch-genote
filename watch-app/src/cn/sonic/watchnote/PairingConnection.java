package cn.sonic.watchnote;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class PairingConnection implements Closeable {
    private static final int MAX_FRAME = 8192;
    private static final int TIMEOUT_MS = 5000;

    private final SSLSocket socket;
    private final DataInputStream input;
    private final DataOutputStream output;

    private PairingConnection(SSLSocket socket) throws IOException {
        this.socket = socket;
        input = new DataInputStream(socket.getInputStream());
        output = new DataOutputStream(socket.getOutputStream());
    }

    static PairingConnection connect(int port, byte[] pin) throws IOException, GeneralSecurityException {
        // Narrow trust override for the one pairing socket. Service HTTPS uses Android's default trust.
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new PinnedCertificate(pin)}, null);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        try {
            socket.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            socket.connect(new InetSocketAddress("127.0.0.1", port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            socket.startHandshake();
            return new PairingConnection(socket);
        } catch (IOException | RuntimeException failure) {
            try {
                socket.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    byte[] readFrame() throws IOException {
        int size = input.readInt();
        if (size <= 0 || size > MAX_FRAME) {
            throw new IOException("Invalid setup frame length");
        }
        byte[] message = new byte[size];
        input.readFully(message);
        return message;
    }

    void writeFrame(byte[] message) throws IOException {
        if (message.length < 1 || message.length > MAX_FRAME) {
            throw new IOException("Invalid setup frame length");
        }
        output.writeInt(message.length);
        output.write(message);
        output.flush();
    }

    static byte[] decodeHex(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid setup key");
        }
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    static String displayCode(String nonce) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(decodeHex(nonce));
        char[] alphabet = "0123456789ABCDEF".toCharArray();
        char[] code = new char[9];
        for (int i = 0; i < 4; i++) {
            int index = i < 2 ? i * 2 : i * 2 + 1;
            code[index] = alphabet[(digest[i] & 0xff) >>> 4];
            code[index + 1] = alphabet[digest[i] & 0xf];
        }
        code[4] = ' ';
        return new String(code);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    private static final class PinnedCertificate implements X509TrustManager {
        private final byte[] pin;

        PinnedCertificate(byte[] pin) {
            this.pin = pin.clone();
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("Missing setup certificate");
            }
            byte[] encoded = chain[0].getEncoded();
            try {
                byte[] actual = MessageDigest.getInstance("SHA-256").digest(encoded);
                if (!MessageDigest.isEqual(pin, actual)) {
                    throw new CertificateException("Setup certificate did not match");
                }
            } catch (GeneralSecurityException error) {
                throw new CertificateException("Setup certificate rejected", error);
            }
            // The ephemeral certificate is trusted only by its pinned identity. The host enforces session expiry.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("This TrustManager is client-only");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
