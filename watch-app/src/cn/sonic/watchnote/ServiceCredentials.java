package cn.sonic.watchnote;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

final class ServiceCredentials {
    private static final String GETNOTE_LIST = "https://openapi.biji.com/open/api/v1/resource/note/list?cursor=0";
    static final String GETNOTE = "getnote";
    static final String XFYUN = "xfyun";
    static final String XFYUN_MODEL = "xfyun_model";
    static final String XFYUN_STANDARD = "xfyun_standard";

    private ServiceCredentials() {}

    static String label(String service) {
        if (GETNOTE.equals(service)) return "得到大脑";
        if (XFYUN_MODEL.equals(service)) return TranscriptionMode.MODEL.label;
        if (XFYUN_STANDARD.equals(service)) return TranscriptionMode.STANDARD.label;
        return "讯飞转写";
    }

    static String statusLabel(String status) {
        switch (status) {
            case "verified": return "已验证";
            case "configured": return "已配置 · 待验证";
            case "rejected": return "凭据或权限无效";
            case "unavailable": return "暂无法验证";
            case "storage_error": return "保存失败";
            default: return "未配置";
        }
    }

    static JSONObject apply(JSONObject payload, Set<String> expected, CredentialStore store) throws JSONException {
        if (payload.length() != expected.size()) {
            throw new JSONException("Setup service selection did not match");
        }
        for (String service : expected) {
            if (!payload.has(service)) {
                throw new JSONException("Setup service selection did not match");
            }
        }
        JSONObject results = new JSONObject();
        for (String service : expected) {
            JSONObject credentials = payload.optJSONObject(service);
            results.put(service, applyService(service, credentials, store));
        }
        return results;
    }

    private static String applyService(String service, JSONObject credentials, CredentialStore store) {
        boolean verify = GETNOTE.equals(service);
        String[] fields = verify ? new String[] {"client_id", "api_key"}
                : XFYUN_STANDARD.equals(service) ? new String[] {"app_id", "api_secret"}
                : new String[] {"app_id", "api_key", "api_secret"};
        if (credentials == null || credentials.length() != fields.length) {
            return "rejected";
        }
        for (String field : fields) {
            Object value = credentials.opt(field);
            if (!(value instanceof String) || !((String) value).matches("[!-~]{1,512}")) {
                return "rejected";
            }
        }
        if (verify) {
            String result = verifyGetNote(credentials);
            if (!"verified".equals(result)) {
                return result;
            }
        }
        // The recording API does not offer a documented credential check without a real transcription job.
        try {
            store.save(service, credentials, verify);
            return verify ? "verified" : "configured";
        } catch (IOException | GeneralSecurityException | JSONException | RuntimeException error) {
            return "storage_error";
        }
    }

    private static String verifyGetNote(JSONObject credentials) {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) new URL(GETNOTE_LIST).openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Authorization", credentials.getString("api_key"));
            connection.setRequestProperty("X-Client-ID", credentials.getString("client_id"));
            connection.setRequestProperty("Accept", "application/json");
            int status = connection.getResponseCode();
            if (status == 400 || status == 401 || status == 403) {
                return "rejected";
            }
            if (status != 200) {
                return "unavailable";
            }
            try (JsonReader reader = new JsonReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    if ("success".equals(reader.nextName()) && reader.peek() == JsonToken.BOOLEAN) {
                        return reader.nextBoolean() ? "verified" : "rejected";
                    }
                    reader.skipValue();
                }
            }
            return "unavailable";
        } catch (IOException | JSONException | RuntimeException error) {
            return "unavailable";
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
