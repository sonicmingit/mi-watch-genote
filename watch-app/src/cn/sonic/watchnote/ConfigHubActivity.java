package cn.sonic.watchnote;

import android.content.Context;
import cn.sonic.watchcfg.WatchConfigActivity;
import cn.sonic.watchcfg.WatchConfigHandler;
import cn.sonic.watchcfg.WatchConfigSchema;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONObject;

/**
 * Watch Config Hub opt-in integration for 手表速记.
 * Coexists with the existing Windows ADB PairingActivity without replacing it.
 */
public final class ConfigHubActivity extends WatchConfigActivity {
    @Override
    protected WatchConfigHandler createConfigHandler() {
        return new WatchConfigHandler() {
            @Override
            public WatchConfigSchema buildSchema(Context context) {
                String versionName = "0.2.1";
                try {
                    versionName = context.getPackageManager()
                            .getPackageInfo(context.getPackageName(), 0).versionName;
                } catch (Exception ignored) {
                }
                return WatchConfigSchema.create(
                                context.getPackageName(),
                                "手表速记",
                                versionName,
                                "国行 Xiaomi Watch 5 语音收件箱凭据与同步参数"
                        )
                        .group("getnote", "得到大脑", "个人 OpenAPI 凭据（手表端自动只读校验，失败保留原凭据）")
                        .text("getnote.client_id", "Client ID", "输入得到 Client ID", "来自得到大脑开放平台", false)
                        .secret("getnote.api_key", "API Key", "输入得到 API Key", "留空保存将保留原密钥", false)
                        .endGroup()
                        .group("xfyun", "讯飞转写", "大模型和标准版共用的凭据，首次取回转写后验证")
                        .text("xfyun.app_id", "App ID", "输入讯飞 App ID", "", false)
                        .secret("xfyun.api_key", "API Key", "输入讯飞 API Key", "", false)
                        .secret("xfyun.api_secret", "API Secret / secretKey", "输入讯飞 API Secret 或标准版 secretKey", "", false)
                        .endGroup()
                        .group("xfyun_model", "讯飞大模型（可选）", "仅当大模型凭据与上方不同才填写，优先于共用凭据")
                        .text("xfyun_model.app_id", "App ID", "输入大模型 App ID", "", false)
                        .secret("xfyun_model.api_key", "API Key", "输入大模型 API Key", "", false)
                        .secret("xfyun_model.api_secret", "API Secret", "输入大模型 API Secret", "", false)
                        .endGroup()
                        .group("xfyun_standard", "讯飞标准版（可选）", "仅当标准版凭据与上方不同才填写，优先于共用凭据")
                        .text("xfyun_standard.app_id", "App ID", "输入标准版 App ID", "", false)
                        .secret("xfyun_standard.api_secret", "secretKey", "输入标准版 secretKey", "", false)
                        .endGroup()
                        .group("sync", "同步设置", "表端联网与上传策略")
                        .bool("sync.wifi_only", "仅 Wi-Fi 同步", false, "开启后仅在连接 Wi-Fi 时上传录音和同步笔记")
                        .select("sync.transcription_mode", "转写方式", SyncJob.transcriptionMode(context).name(),
                                modeOptions(), "自动会先用大模型，大模型明确拒绝凭据时改用标准版")
                        .endGroup();
            }

            @Override
            public JSONObject currentStatus(Context context) {
                JSONObject status = new JSONObject();
                try {
                    JSONObject snapshot = new CredentialStore(context).statusSnapshot();
                    status.put(ServiceCredentials.GETNOTE, snapshot.optString(ServiceCredentials.GETNOTE, "unconfigured"));
                    for (String service : new String[] {ServiceCredentials.XFYUN, ServiceCredentials.XFYUN_MODEL,
                            ServiceCredentials.XFYUN_STANDARD}) {
                        status.put(service, snapshot.optString(service, "unconfigured"));
                    }
                    status.put("transcription_mode", SyncJob.transcriptionMode(context).name());
                    status.put("wifi_only", SyncJob.wifiOnly(context) ? "on" : "off");
                } catch (Exception ignored) {
                }
                return status;
            }

            @Override
            public ApplyResult applyConfig(Context context, JSONObject values, int revision) {
                JSONObject groupStatuses = new JSONObject();
                StringBuilder summary = new StringBuilder();
                boolean allOk = true;
                boolean credUpdated = false;

                try {
                    String modeValue = values.optString("sync.transcription_mode", "");
                    TranscriptionMode requestedMode = null;
                    if (!modeValue.isEmpty()) {
                        TranscriptionMode mode = TranscriptionMode.fromPreference(modeValue);
                        if (!mode.name().equals(modeValue)) {
                            allOk = false;
                            summary.append("转写方式无效");
                        } else if (mode != SyncJob.transcriptionMode(context)) {
                            requestedMode = mode;
                            summary.append("转写方式:").append(mode.label);
                        }
                    }

                    JSONObject payload = new JSONObject();
                    Set<String> expected = new LinkedHashSet<>();

                    String gnClient = values.optString("getnote.client_id", "").trim();
                    String gnKey = values.optString("getnote.api_key", "").trim();
                    if (!gnClient.isEmpty() || !gnKey.isEmpty()) {
                        JSONObject gn = new JSONObject();
                        gn.put("client_id", gnClient);
                        gn.put("api_key", gnKey);
                        payload.put(ServiceCredentials.GETNOTE, gn);
                        expected.add(ServiceCredentials.GETNOTE);
                    }

                    String xfApp = values.optString("xfyun.app_id", "").trim();
                    String xfKey = values.optString("xfyun.api_key", "").trim();
                    String xfSecret = values.optString("xfyun.api_secret", "").trim();
                    if (!xfApp.isEmpty() || !xfKey.isEmpty() || !xfSecret.isEmpty()) {
                        JSONObject xf = new JSONObject();
                        xf.put("app_id", xfApp);
                        xf.put("api_key", xfKey);
                        xf.put("api_secret", xfSecret);
                        payload.put(ServiceCredentials.XFYUN, xf);
                        expected.add(ServiceCredentials.XFYUN);
                    }

                    String mdApp = values.optString("xfyun_model.app_id", "").trim();
                    String mdKey = values.optString("xfyun_model.api_key", "").trim();
                    String mdSecret = values.optString("xfyun_model.api_secret", "").trim();
                    if (!mdApp.isEmpty() || !mdKey.isEmpty() || !mdSecret.isEmpty()) {
                        payload.put(ServiceCredentials.XFYUN_MODEL, new JSONObject()
                                .put("app_id", mdApp).put("api_key", mdKey).put("api_secret", mdSecret));
                        expected.add(ServiceCredentials.XFYUN_MODEL);
                    }

                    String stApp = values.optString("xfyun_standard.app_id", "").trim();
                    String stSecret = values.optString("xfyun_standard.api_secret", "").trim();
                    if (!stApp.isEmpty() || !stSecret.isEmpty()) {
                        payload.put(ServiceCredentials.XFYUN_STANDARD, new JSONObject()
                                .put("app_id", stApp).put("api_secret", stSecret));
                        expected.add(ServiceCredentials.XFYUN_STANDARD);
                    }

                    if (!expected.isEmpty()) {
                        CredentialStore store = new CredentialStore(context);
                        JSONObject results = ServiceCredentials.apply(payload, expected, store);
                        for (String svc : expected) {
                            String st = results.optString(svc, "rejected");
                            groupStatuses.put(svc, st);
                            if (summary.length() > 0) summary.append(" / ");
                            summary.append(ServiceCredentials.label(svc))
                                    .append(":")
                                    .append(ServiceCredentials.statusLabel(st));
                            if ("verified".equals(st) || "configured".equals(st)) {
                                credUpdated = true;
                            } else {
                                allOk = false;
                            }
                        }
                    }

                    if (requestedMode != null && allOk) SyncJob.setTranscriptionMode(context, requestedMode);
                    if (values.has("sync.wifi_only")) {
                        boolean wifiOnly = values.optBoolean("sync.wifi_only", false);
                        SyncJob.setWifiOnly(context, wifiOnly);
                        groupStatuses.put("sync", wifiOnly ? "wifi_only_on" : "wifi_only_off");
                    }
                    if (credUpdated) {
                        SyncJob.configurationChanged(context);
                    }
                    if (summary.length() == 0) {
                        summary.append("同步设置已更新");
                    }
                } catch (Exception err) {
                    allOk = false;
                    summary.append("应用配置出错: ").append(err.getMessage());
                }

                return new ApplyResult(allOk, summary.toString(), groupStatuses);
            }
        };
    }

    private static String[][] modeOptions() {
        TranscriptionMode[] modes = TranscriptionMode.values();
        String[][] options = new String[modes.length][];
        for (int i = 0; i < modes.length; i++) options[i] = new String[] {modes[i].name(), modes[i].label};
        return options;
    }
}
