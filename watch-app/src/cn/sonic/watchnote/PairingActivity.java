package cn.sonic.watchnote;

import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.window.OnBackInvokedDispatcher;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

public final class PairingActivity extends WatchActivity {
    private static final int PROTOCOL = 1;
    private static final long PROMPT_TIMEOUT_MS = 150_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable expirePrompt = () -> showMessage("配对已超时", "请在电脑重新发起。");
    private Invitation invitation;
    private boolean processing;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        if (saved == null) {
            showPrompt(getIntent());
        } else {
            showMessage("本次配置已结束", "请查看配置状态，或在电脑重新发起。");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!processing) {
            setIntent(intent);
            showPrompt(intent);
        }
    }

    private void showPrompt(Intent intent) {
        handler.removeCallbacks(expirePrompt);
        try {
            invitation = Invitation.parse(intent);
            LinearLayout panel = page("确认配对");
            TextView code = text(panel, PairingConnection.displayCode(invitation.nonce), 22, false, 7);
            code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            text(panel, "核对电脑配对码", 12, true, 2);
            text(panel, invitation.services.size() == 2 ? "得到大脑 · 讯飞转写"
                    : ServiceCredentials.label(invitation.services.iterator().next()), 12, true, 4);
            addChoices(panel, button("取消", false, this::decline), button("确认", true, this::accept));
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            handler.postDelayed(expirePrompt, PROMPT_TIMEOUT_MS);
        } catch (RuntimeException | GeneralSecurityException error) {
            showMessage("配对信息无效", "请在电脑重新发起。");
        }
    }

    private void accept() {
        if (invitation == null || processing) {
            return;
        }
        Invitation active = invitation;
        invitation = null;
        processing = true;
        handler.removeCallbacks(expirePrompt);
        LinearLayout panel = page("正在配置");
        text(panel, "正在验证并保存凭据…", 13, true, 12);
        new Thread(() -> receive(active), "watchnote-setup").start();
    }

    private void receive(Invitation active) {
        JSONObject savedResults = null;
        try (PairingConnection connection = PairingConnection.connect(active.port, active.pin)) {
            send(connection, active.hello("receive"));
            byte[] frame = connection.readFrame();
            try {
                JSONObject message = new JSONObject(new String(frame, StandardCharsets.UTF_8));
                if (message.optInt("protocol", -1) != PROTOCOL) {
                    throw new JSONException("Unexpected setup protocol");
                }
                savedResults = ServiceCredentials.apply(message.getJSONObject("credentials"), active.services,
                        new CredentialStore(getApplicationContext()));
                for (String service : active.services) {
                    String result = savedResults.optString(service);
                    if ("verified".equals(result) || "configured".equals(result)) {
                        SyncJob.configurationChanged(getApplicationContext());
                        break;
                    }
                }
            } finally {
                Arrays.fill(frame, (byte) 0);
            }
            JSONObject acknowledgement = new JSONObject();
            acknowledgement.put("protocol", PROTOCOL);
            acknowledgement.put("kind", "result");
            acknowledgement.put("results", savedResults);
            send(connection, acknowledgement);
        } catch (IOException | GeneralSecurityException | JSONException | RuntimeException error) {
            // The on-watch storage result is authoritative if the connection drops during acknowledgement.
        }
        final JSONObject results = savedResults;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (results == null) {
                showMessage("连接未完成", "请检查电脑工具后重新配对。");
            } else {
                showResults(active.services, results);
            }
        });
    }

    private void decline() {
        Invitation active = invitation;
        if (active != null) {
            invitation = null;
            new Thread(() -> {
                try (PairingConnection connection = PairingConnection.connect(active.port, active.pin)) {
                    send(connection, active.hello("cancel"));
                } catch (IOException | GeneralSecurityException | JSONException | RuntimeException ignored) {
                    // The PC will retire an unreachable session at its deadline.
                }
            }, "watchnote-decline").start();
        }
        finish();
    }

    private void showMessage(String heading, String detail) {
        clearPrompt();
        LinearLayout panel = page(heading);
        text(panel, detail, 13, true, 12);
        addAction(panel, button("返回配置", false, this::openConfiguration), 12);
    }

    private void showResults(Set<String> services, JSONObject results) {
        clearPrompt();
        LinearLayout panel = page("配置结果");
        for (String service : services) {
            text(panel, ServiceCredentials.label(service), 14, false, 9);
            text(panel, ServiceCredentials.statusLabel(results.optString(service)), 12, true, 1);
        }
        addAction(panel, button("返回配置", false, this::openConfiguration), 12);
    }

    private void clearPrompt() {
        processing = false;
        invitation = null;
        handler.removeCallbacks(expirePrompt);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setIntent(new Intent());
    }

    private void openConfiguration() {
        Intent main = new Intent(this, MainActivity.class);
        main.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(main);
        finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        back();
    }

    private void back() {
        if (!processing) {
            decline();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(expirePrompt);
        super.onDestroy();
    }

    private static void send(PairingConnection connection, JSONObject message) throws IOException {
        connection.writeFrame(message.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static final class Invitation {
        final int port;
        final byte[] pin;
        final String nonce;
        final Set<String> services;

        private Invitation(int port, byte[] pin, String nonce, Set<String> services) {
            this.port = port;
            this.pin = pin;
            this.nonce = nonce;
            this.services = services;
        }

        static Invitation parse(Intent intent) {
            int port = intent.getIntExtra("port", -1);
            String selections = intent.getStringExtra("services");
            if (port < 1024 || port > 65535 || selections == null || selections.length() > 13) {
                throw new IllegalArgumentException("Invalid invitation");
            }
            Set<String> services = new LinkedHashSet<>();
            for (String service : selections.split(",", -1)) {
                if ((!ServiceCredentials.GETNOTE.equals(service) && !ServiceCredentials.XFYUN.equals(service))
                        || !services.add(service)) {
                    throw new IllegalArgumentException("Invalid service selection");
                }
            }
            byte[] pin = PairingConnection.decodeHex(intent.getStringExtra("pin"));
            String nonce = intent.getStringExtra("nonce");
            PairingConnection.decodeHex(nonce);
            return new Invitation(port, pin, nonce, services);
        }

        JSONObject hello(String kind) throws JSONException {
            JSONObject message = new JSONObject();
            message.put("protocol", PROTOCOL);
            message.put("kind", kind);
            message.put("nonce", nonce);
            return message;
        }
    }
}
