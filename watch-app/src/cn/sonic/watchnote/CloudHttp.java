package cn.sonic.watchnote;

import android.net.Network;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

final class CloudHttp {
    private final Network network;
    private final BooleanSupplier stopped;

    CloudHttp(Network network, BooleanSupplier stopped) {
        this.network = network;
        this.stopped = stopped;
    }

    Response request(String url, Map<String, String> headers, InputStream body, long length) throws IOException {
        if (stopped.getAsBoolean()) throw new IOException("Sync paused");
        URL address = new URL(url);
        HttpsURLConnection connection = (HttpsURLConnection) network.openConnection(address);
        try {
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(18000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(length);
                try (OutputStream output = connection.getOutputStream()) {
                    copy(body, output, length, stopped);
                }
            }
            int status = connection.getResponseCode();
            JSONObject result = null;
            try (InputStream input = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
                if (input != null) {
                    ByteArrayOutputStream data = new ByteArrayOutputStream();
                    copy(input, data, 2_000_000, stopped);
                    try {
                        result = new JSONObject(data.toString(StandardCharsets.UTF_8.name()));
                    } catch (JSONException ignored) {
                        // Status can still prove that some requests were rejected.
                    }
                }
            }
            String requestId = connection.getHeaderField("X-Request-ID");
            return new Response(status, result, token(requestId), retryDelay(connection.getHeaderField("Retry-After")));
        } finally {
            connection.disconnect();
        }
    }

    private static void copy(InputStream source, OutputStream target, long limit, BooleanSupplier stopped) throws IOException {
        long remaining = limit;
        byte[] buffer = new byte[16 * 1024];
        while (remaining > 0) {
            if (stopped.getAsBoolean()) throw new IOException("Sync paused");
            int count = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) return;
            target.write(buffer, 0, count);
            remaining -= count;
        }
    }

    static String token(String value) {
        return value != null && value.matches("[A-Za-z0-9._-]{1,96}") ? value : "";
    }

    private static long retryDelay(String header) {
        if (header == null) return 0;
        try {
            return Math.max(0, Math.min(86400, Long.parseLong(header.trim()))) * 1000;
        } catch (NumberFormatException ignored) {
            try {
                long millis = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return Math.min(86400000, Math.max(0, millis - System.currentTimeMillis()));
            } catch (RuntimeException invalidDate) {
                return 0;
            }
        }
    }

    static final class Response {
        final int status;
        final JSONObject json;
        final String requestId;
        final long retryMillis;

        Response(int status, JSONObject json, String requestId, long retryMillis) {
            this.status = status;
            this.json = json;
            this.requestId = requestId;
            this.retryMillis = retryMillis;
        }
    }
}
