package cn.sonic.watchnote;

import android.content.ContentResolver;
import android.net.Uri;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class VoiceApis {
    private static final String XFYUN = "https://office-api-ist-dx.iflyaisol.com/v2/";
    private static final String XFYUN_STANDARD = "https://raasr.xfyun.cn/v2/api/";
    static final String LEGACY_UNKNOWN_KEY = "讯飞请求未成功（000002）";
    static final String LEGACY_BAD_SIGNATURE = "讯飞凭据或服务权限未通过（100009）";
    private static final String GETNOTE = "https://openapi.biji.com/open/api/v1/resource/note/";
    private static final DateTimeFormatter SIGNED_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxx", Locale.ROOT);
    private static final SecureRandom RANDOM = new SecureRandom();
    private final CloudHttp http;

    VoiceApis(CloudHttp http) { this.http = http; }

    static String nonce() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder nonce = new StringBuilder(16);
        for (int i = 0; i < 16; i++) nonce.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return nonce.toString();
    }

    Order upload(ContentResolver resolver, VoiceNote note, CredentialStore.Account account)
            throws IOException, JSONException, GeneralSecurityException, Failure {
        if (!note.standardAsr) {
            try {
                return uploadTo(resolver, note, account, false);
            } catch (Failure rejected) {
                // Only the explicit pre-order credential rejection permits a second upload.
                if (rejected.kind != Kind.MODEL_AUTH_REJECTED) throw rejected;
            }
        }
        return uploadTo(resolver, note, account, true);
    }

    private Order uploadTo(ContentResolver resolver, VoiceNote note, CredentialStore.Account account, boolean standard)
            throws IOException, JSONException, GeneralSecurityException, Failure {
        Map<String, String> query = standard ? standardQuery(account) : asrQuery(note, account);
        query.put("appId", account.values.getString("app_id"));
        query.put("fileSize", Long.toString(note.bytes));
        query.put("fileName", note.filename);
        if (standard) {
            query.put("duration", Long.toString(Math.max(1, note.duration)));
            query.put("language", "cn");
        } else {
            query.put("durationCheckDisable", "true");
            query.put("language", "autodialect");
        }
        query.put("audioMode", "fileStream");
        try (InputStream audio = resolver.openInputStream(Uri.parse(note.uri))) {
            if (audio == null) throw new FileNotFoundException("Local audio is missing");
            JSONObject content = asrRequest("upload", account, query, "application/octet-stream", audio, note.bytes, true, standard);
            String id = CloudHttp.token(content.getString("orderId"));
            if (id.isEmpty()) throw new JSONException("Missing order ID");
            return new Order(id, content.optLong("taskEstimateTime"), standard);
        }
    }

    String transcript(VoiceNote note, CredentialStore.Account account)
            throws IOException, JSONException, GeneralSecurityException, Failure {
        Map<String, String> query = note.standardAsr ? standardQuery(account) : asrQuery(note, account);
        query.put("orderId", note.orderId);
        query.put("resultType", "transfer");
        JSONObject content = asrRequest("getResult", account, query, "application/json", jsonBody("{}"), 2, false, note.standardAsr);
        JSONObject order = content.getJSONObject("orderInfo");
        if (!note.orderId.equals(order.getString("orderId"))) throw new JSONException("Unexpected order ID");
        int status = order.getInt("status");
        if (status == 0 || status == 3) return null;
        if (status == -1) {
            int failure = order.optInt("failType");
            throw new Failure(Kind.ORDER_FAILED, failure == 6 ? "音频没有可识别的语音" : "讯飞订单失败（" + failure + "）", 0);
        }
        if (status != 4) throw new JSONException("Unexpected order status");
        String text = parseTranscript(content.get("orderResult"));
        if (text.isEmpty()) throw new Failure(Kind.ORDER_FAILED, "讯飞未识别出文字，可回听原音", 0);
        return text;
    }

    private JSONObject asrRequest(String path, CredentialStore.Account account, Map<String, String> query,
            String contentType, InputStream body, long bytes, boolean write, boolean standard)
            throws IOException, JSONException, GeneralSecurityException, Failure {
        String encoded = canonicalQuery(query);
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", contentType);
        if (!standard) headers.put("signature", sign(encoded, account.values.getString("api_secret")));
        CloudHttp.Response response = http.request((standard ? XFYUN_STANDARD : XFYUN) + path + "?" + encoded, headers, body, bytes);
        JSONObject json = response.json;
        checkHttp("讯飞", response, write);
        String code = json == null ? "" : json.optString("code");
        if ("000000".equals(code) || "0".equals(code)) return json.getJSONObject("content");
        String safe = CloudHttp.token(code);
        String message = "讯飞请求未成功" + (safe.isEmpty() ? "" : "（" + safe + "）");
        if (!standard && write && ("000002".equals(code) || "100009".equals(code))) {
            throw new Failure(Kind.MODEL_AUTH_REJECTED, message, 0);
        }
        if (standard && ("26625".equals(code) || "26633".equals(code))) {
            throw failure(Kind.REJECTED, "讯飞标准版转写时长不足（" + code + "）", response);
        }
        if (standard && "26607".equals(code)) {
            throw failure(Kind.CONFIG, "讯飞标准版语种未开通或已过期（26607）", response);
        }
        if ("000002".equals(code) || "100007".equals(code) || "100009".equals(code) || "26601".equals(code)) {
            throw failure(Kind.CONFIG, "讯飞凭据或服务权限未通过（" + code + "）", response);
        }
        if ("100012".equals(code) || (standard && ("26603".equals(code) || (!write && "26604".equals(code))))) {
            throw new Failure(Kind.RETRY, message, response.retryMillis);
        }
        if (!write && ("100013".equals(code) || (standard && "26605".equals(code)))) throw new Failure(Kind.PENDING, "", 0);
        if (!write && ("100001".equals(code) || "100037".equals(code) || "26602".equals(code))) throw new Failure(Kind.ORDER_FAILED, message, 0);
        if (standard && ("26606".equals(code) || "26610".equals(code) || "26621".equals(code)
                || "26622".equals(code) || "26623".equals(code) || "26631".equals(code) || "26632".equals(code))) {
            throw failure(Kind.REJECTED, message, response);
        }
        if ("000001".equals(code) || "100003".equals(code) || "100008".equals(code) || "100030".equals(code)) {
            throw new Failure(Kind.REJECTED, message, 0);
        }
        throw new Failure(write ? Kind.UNKNOWN : Kind.RETRY, message, response.retryMillis);
    }

    private static Map<String, String> asrQuery(VoiceNote note, CredentialStore.Account account) throws JSONException {
        Map<String, String> query = new HashMap<>();
        query.put("accessKeyId", account.values.getString("api_key"));
        query.put("dateTime", SIGNED_TIME.format(OffsetDateTime.now()));
        query.put("signatureRandom", note.orderNonce);
        return query;
    }

    private static Map<String, String> standardQuery(CredentialStore.Account account)
            throws GeneralSecurityException, JSONException {
        String appId = account.values.getString("app_id");
        String ts = Long.toString(Instant.now().getEpochSecond());
        byte[] digest = MessageDigest.getInstance("MD5").digest((appId + ts).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(32);
        for (byte value : digest) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        Map<String, String> query = new HashMap<>();
        query.put("appId", appId);
        query.put("ts", ts);
        query.put("signa", sign(hex.toString(), account.values.getString("api_secret")));
        return query;
    }

    String saveNote(VoiceNote note, CredentialStore.Account account) throws JSONException, IOException, Failure {
        JSONObject noteBody = new JSONObject().put("note_type", "plain_text").put("title", note.title())
                .put("content", note.markdown()).put("tags", new JSONArray().put("手表记录"));
        return noteId(getNote("save", account, noteBody).get("note_id"));
    }

    Page find(VoiceNote note, CredentialStore.Account account) throws JSONException, IOException, Failure {
        String path = "list" + (note.cursor.isEmpty() ? "" : "?cursor=" + encode(note.cursor));
        JSONObject page = getNote(path, account, null);
        JSONArray items = page.getJSONArray("notes");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (item.optString("content").contains(note.marker())) {
                return new Page(noteId(item.get("note_id")), "");
            }
            // A shortened list preview may omit the marker. Check same-title entries through their detail API.
            if (note.title().equals(item.optString("title")) && item.has("note_id")) {
                String id = noteId(item.get("note_id"));
                JSONObject detail = getNote("detail?id=" + encode(id), account, null).getJSONObject("note");
                if (detail.optString("content").contains(note.marker())) return new Page(id, "");
            }
        }
        String next = page.optBoolean("has_more") ? page.optString("cursor") : "";
        if (page.optBoolean("has_more") && (next.isEmpty() || next.equals(note.cursor))) {
            throw new JSONException("Invalid note list cursor");
        }
        return new Page("", next);
    }

    private JSONObject getNote(String path, CredentialStore.Account account, JSONObject body)
            throws IOException, JSONException, Failure {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Client-ID", account.values.getString("client_id"));
        headers.put("Authorization", account.values.getString("api_key"));
        byte[] bytes = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes != null) headers.put("Content-Type", "application/json");
        CloudHttp.Response response = http.request(GETNOTE + path, headers,
                bytes == null ? null : new ByteArrayInputStream(bytes), bytes == null ? 0 : bytes.length);
        checkHttp("得到", response, body != null);
        JSONObject json = response.json;
        if (json != null && json.optBoolean("success")) return json.getJSONObject("data");
        JSONObject error = json == null ? null : json.optJSONObject("error");
        String code = error == null ? "" : error.optString("code");
        if ("unauthorized".equals(code) || "forbidden".equals(code)) throw failure(Kind.CONFIG, "得到凭据或权限无效", response);
        if ("invalid_argument".equals(code) || "bad_request".equals(code)) throw failure(Kind.REJECTED, "得到拒绝了笔记内容", response);
        throw failure(body != null ? Kind.UNKNOWN : Kind.RETRY, "得到响应未确认", response);
    }

    private static void checkHttp(String source, CloudHttp.Response response, boolean write) throws Failure {
        int status = response.status;
        if (status >= 200 && status < 300) return;
        String message = source + "请求失败（HTTP " + status + "）";
        if (status == 401 || status == 403) throw failure(Kind.CONFIG, message, response);
        if (status == 400 || status == 413 || status == 415 || status == 422) throw failure(Kind.REJECTED, message, response);
        JSONObject error = response.json == null ? null : response.json.optJSONObject("error");
        JSONObject detail = error == null ? null : error.optJSONObject("rate_limit_detail");
        if (status == 429 && (!write || "讯飞".equals(source)
                || (detail != null && "not_executed".equals(detail.optString("request_execution"))))) {
            throw failure(Kind.RETRY, message, response);
        }
        throw failure(write ? Kind.UNKNOWN : Kind.RETRY, message, response);
    }

    private static Failure failure(Kind kind, String message, CloudHttp.Response response) {
        String request = response.requestId;
        if (request.isEmpty() && response.json != null) request = CloudHttp.token(response.json.optString("request_id"));
        if (!request.isEmpty()) android.util.Log.i("WatchNote", message + " request_id=" + request);
        return new Failure(kind, message, response.retryMillis);
    }

    static String canonicalQuery(Map<String, String> values) throws IOException {
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : new TreeMap<>(values).entrySet()) {
            String value = entry.getValue();
            if (value == null || value.isEmpty()) continue;
            if (query.length() != 0) query.append('&');
            query.append(encode(entry.getKey())).append('=').append(encode(value));
        }
        return query.toString();
    }

    static String sign(String query, String secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(mac.doFinal(query.getBytes(StandardCharsets.UTF_8)));
    }

    static String parseTranscript(Object value) throws JSONException {
        JSONObject result = object(value);
        JSONArray segments = result.optJSONArray("lattice2");
        if (segments == null || segments.length() == 0) segments = result.getJSONArray("lattice");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < segments.length(); i++) {
            JSONObject sentence = object(segments.getJSONObject(i).get("json_1best")).getJSONObject("st");
            JSONArray runs = sentence.getJSONArray("rt");
            for (int j = 0; j < runs.length(); j++) {
                JSONArray words = runs.getJSONObject(j).getJSONArray("ws");
                for (int k = 0; k < words.length(); k++) {
                    JSONArray alternatives = words.getJSONObject(k).optJSONArray("cw");
                    if (alternatives == null || alternatives.length() == 0) continue;
                    JSONObject best = alternatives.getJSONObject(0);
                    if ("g".equals(best.optString("wp"))) text.append('\n');
                    text.append(best.getString("w"));
                }
            }
        }
        return text.toString().trim();
    }

    private static JSONObject object(Object value) throws JSONException {
        if (value instanceof JSONObject) return (JSONObject) value;
        if (value instanceof String) return new JSONObject((String) value);
        throw new JSONException("Expected JSON object");
    }

    private static String noteId(Object value) throws JSONException {
        String id = String.valueOf(value);
        if (!(value instanceof String || value instanceof Long || value instanceof Integer) || !id.matches("[0-9]{1,24}")) {
            throw new JSONException("Missing or invalid note ID");
        }
        return id;
    }

    private static String encode(String value) throws IOException { return URLEncoder.encode(value, "UTF-8"); }
    private static InputStream jsonBody(String value) { return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)); }

    enum Kind { CONFIG, MODEL_AUTH_REJECTED, REJECTED, RETRY, UNKNOWN, PENDING, ORDER_FAILED }

    static final class Failure extends Exception {
        final Kind kind;
        final long retryMillis;

        Failure(Kind kind, String message, long retryMillis) {
            super(message);
            this.kind = kind;
            this.retryMillis = retryMillis;
        }
    }

    static final class Order {
        final String id;
        final long estimate;
        final boolean standard;
        Order(String id, long estimate, boolean standard) { this.id = id; this.estimate = estimate; this.standard = standard; }
    }

    static final class Page {
        final String id;
        final String next;
        Page(String id, String next) { this.id = id; this.next = next; }
    }
}
