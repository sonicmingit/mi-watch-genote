package cn.sonic.watchnote;

import android.Manifest;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public final class MainActivity extends WatchActivity {
    private enum Screen { HOME, RECORDING, SAVED, HISTORY, DETAIL, SETTINGS, TRANSCRIPTION }

    private static final int MIC_PERMISSION = 17;
    private static final ExecutorService LOCAL = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean RECOVERED = new AtomicBoolean();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { refresh(); }
    };
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            RecordingService.Capture capture = RecordingService.active;
            if (screen == Screen.RECORDING && capture != null && elapsed != null) {
                elapsed.setText(VoiceNote.elapsed(capture.elapsed()));
            } else if (screen == Screen.DETAIL) {
                updatePlayer();
            }
            handler.postDelayed(this, 400);
        }
    };

    private Screen screen = Screen.HOME;
    private Screen detailFrom = Screen.HISTORY;
    private boolean launching;
    private String selected = "";
    private TextView elapsed;
    private ScrollView scroller;
    private MediaPlayer player;
    private boolean playerReady;
    private int pendingSeek;
    private TextView playerPosition;
    private Button playerControl;
    private String playerFailure = "";

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        if (RecordingService.active != null) screen = Screen.RECORDING;
        if (RECOVERED.compareAndSet(false, true)) {
            Context app = getApplicationContext();
            LOCAL.execute(() -> recover(app));
        }
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(NoteStore.CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(changes, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(changes, filter);
        handler.post(ticker);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        SyncJob.kick(this);
    }

    @Override protected void onStop() {
        unregisterReceiver(changes);
        handler.removeCallbacks(ticker);
        releasePlayer();
        super.onStop();
    }

    private void refresh() {
        if (isFinishing() || isDestroyed()) return;
        if (screen == Screen.RECORDING && RecordingService.active == null && !launching) {
            selected = RecordingService.lastSaved;
            screen = selected.isEmpty() ? Screen.HOME : Screen.SAVED;
        }
        draw(true);
    }

    private void open(Screen next) {
        if (screen == Screen.DETAIL && next != Screen.DETAIL) {
            releasePlayer();
            playerFailure = "";
        }
        screen = next;
        draw(false);
    }

    private void draw(boolean preserveScroll) {
        int scroll = preserveScroll && scroller != null ? scroller.getScrollY() : 0;
        elapsed = null;
        playerPosition = null;
        playerControl = null;
        try {
            switch (screen) {
                case HOME: home(); break;
                case RECORDING: recording(); break;
                case SAVED: saved(new NoteStore(this).get(selected)); break;
                case HISTORY: history(); break;
                case DETAIL: detail(new NoteStore(this).get(selected)); break;
                case SETTINGS: settings(); break;
                case TRANSCRIPTION: transcriptionSettings(); break;
            }
        } catch (IOException error) {
            LinearLayout panel = page("无法读取记录");
            addAction(panel, button("返回首页", false, () -> open(Screen.HOME)), 12);
        }
        ViewGroup content = findViewById(android.R.id.content);
        scroller = content != null && content.getChildAt(0) instanceof ScrollView
                ? (ScrollView) content.getChildAt(0) : null;
        if (scroll > 0 && scroller != null) {
            ScrollView view = scroller;
            view.post(() -> view.scrollTo(0, scroll));
        }
    }

    private void home() {
        LinearLayout panel = page("手表速记");
        boolean active = RecordingService.active != null;
        Button primary = button(active ? "返回录音" : "录音", true,
                active ? () -> open(Screen.RECORDING) : this::askMic);
        primary.setTextSize(18);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(dp(92), dp(78));
        place.topMargin = dp(14);
        panel.addView(primary, place);
        addChoices(panel, button("最近记录", false, () -> open(Screen.HISTORY)),
                button("设置", false, () -> open(Screen.SETTINGS)));
        if (!RecordingService.lastProblem.isEmpty()) text(panel, RecordingService.lastProblem, 11, true, 6);
    }

    private void askMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
        } else startRecording();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != MIC_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startRecording();
        else {
            RecordingService.lastProblem = "请允许麦克风权限后再录音";
            open(Screen.HOME);
        }
    }

    private void startRecording() {
        if (launching || RecordingService.active != null) return;
        launching = true;
        RecordingService.lastSaved = "";
        RecordingService.lastProblem = "";
        try {
            startForegroundService(new Intent(this, RecordingService.class));
            open(Screen.RECORDING);
            handler.postDelayed(() -> {
                launching = false;
                if (screen == Screen.RECORDING && RecordingService.active == null && RecordingService.lastSaved.isEmpty()
                        && RecordingService.lastProblem.isEmpty()) RecordingService.lastProblem = "录音启动超时";
                refresh();
            }, 2800);
        } catch (RuntimeException error) {
            launching = false;
            RecordingService.lastProblem = "暂时无法启动录音";
            open(Screen.HOME);
        }
    }

    private void recording() {
        RecordingService.Capture capture = RecordingService.active;
        if (capture != null || !RecordingService.lastProblem.isEmpty()) launching = false;
        boolean ready = capture != null && capture.started && !capture.stopping;
        LinearLayout panel = page(capture == null || !capture.started ? "正在启动" : capture.stopping ? "正在保存" : "录音中");
        elapsed = text(panel, VoiceNote.elapsed(capture == null ? 0 : capture.elapsed()), 36, false, 9);
        elapsed.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        String marks = capture == null ? "" : capture.markLabel();
        text(panel, marks.isEmpty() ? (ready ? " " : "请稍候") : marks, 12, true, 2);
        if (ready) {
            addChoices(panel, button("打点", false, () -> {
                if (capture.mark()) RecordingService.vibrate(this, 22);
                draw(false);
            }), button("停止", true, () -> {
                capture.stopping = true;
                draw(false);
            }));
        }
    }

    private void saved(VoiceNote note) {
        LinearLayout panel = page("已保存");
        text(panel, status(note), 15, false, 12);
        text(panel, VoiceNote.elapsed(note.duration) + (note.marks.isEmpty() ? "" : " · " + note.marks.size() + " 个打点"), 12, true, 6);
        if (!RecordingService.lastProblem.isEmpty()) text(panel, RecordingService.lastProblem, 11, true, 5);
        addChoices(panel, button("返回首页", false, () -> open(Screen.HOME)),
                button("查看", false, () -> showDetail(note.id, Screen.SAVED)));
    }

    private void history() throws IOException {
        LinearLayout panel = page("最近记录");
        int shown = 0;
        for (VoiceNote note : new NoteStore(this).all()) {
            if (note.phase == VoiceNote.Phase.CAPTURING) continue;
            Button card = button(note.title() + "\n" + note.dateLabel() + " · " + status(note), false,
                    () -> showDetail(note.id, Screen.HISTORY));
            card.setTextSize(12);
            card.setMaxLines(3);
            LinearLayout.LayoutParams item = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
            item.topMargin = dp(7);
            panel.addView(card, item);
            shown++;
        }
        if (shown == 0) text(panel, "还没有录音", 13, true, 12);
        addAction(panel, button("返回首页", false, () -> open(Screen.HOME)), 10);
    }

    private void showDetail(String id, Screen origin) {
        selected = id;
        detailFrom = origin;
        open(Screen.DETAIL);
    }

    private void detail(VoiceNote note) {
        LinearLayout panel = page(note.title());
        text(panel, note.dateLabel() + " · " + VoiceNote.elapsed(note.duration), 12, true, 5);
        text(panel, "手表记录 · " + status(note), 12, false, 5);
        if (!note.orderId.isEmpty() && note.phase != VoiceNote.Phase.AUDIO_READY) {
            text(panel, "转写 · " + (note.standardAsr ? TranscriptionMode.STANDARD : TranscriptionMode.MODEL).label, 11, true, 3);
        }
        if (!note.problem.isEmpty()) text(panel, note.problem, 11, true, 5);
        boolean hasAudio = !note.uri.isEmpty() && note.phase != VoiceNote.Phase.LOCAL_SAVE;
        if (hasAudio) {
            playerPosition = text(panel, "00:00 / " + VoiceNote.elapsed(note.duration), 12, true, 7);
            playerControl = button("播放原音", false, () -> play(note, -1));
            addAction(panel, playerControl, 5);
            updatePlayer();
        } else if (note.audioRemoved) text(panel, "原音已清理", 12, true, 8);
        if (!playerFailure.isEmpty()) text(panel, playerFailure, 11, true, 5);
        for (long mark : note.marks) {
            String label = "打点 " + VoiceNote.elapsed(mark);
            if (hasAudio) addAction(panel, button(label, false, () -> play(note, (int) mark)), 5);
            else text(panel, label, 12, true, 4);
        }
        if (!note.transcript.isEmpty()) {
            TextView words = text(panel, note.transcript, 14, false, 10);
            words.setGravity(Gravity.START);
            words.setLineSpacing(dp(3), 1f);
        }
        detailActions(panel, note);
        addAction(panel, button("返回", false, this::back), 8);
    }

    private void detailActions(LinearLayout panel, VoiceNote note) {
        switch (note.phase) {
            case LOCAL_SAVE:
                addAction(panel, button("重试保存原音", false, () -> retryLocal(note.id)), 7);
                break;
            case UPLOAD_UNKNOWN:
                if (SyncJob.isSending(note)) break;
                addAction(panel, button("重新提交转写", false, () -> new AlertDialog.Builder(this)
                        .setTitle("重新提交转写？").setMessage("上次收件未确认，重新提交可能消耗讯飞额度。")
                        .setNegativeButton("取消", null).setPositiveButton("重新提交", (d, w) -> SyncJob.retry(this, note.id, true)).show()), 7);
                break;
            case NOTE_UNKNOWN:
                if (!SyncJob.isSending(note)) addAction(panel, button("核对得到笔记", false, () -> SyncJob.retry(this, note.id, false)), 7);
                break;
            case SYNCED:
                if (!note.audioRemoved) addAction(panel, button("清理本地原音", false, () -> askClean(note.id)), 7);
                break;
            default:
                if (!note.problem.isEmpty() && (!note.waitingForConfig || note.phase == VoiceNote.Phase.AUDIO_READY)) {
                    addAction(panel, button("重试同步", false, () -> SyncJob.retry(this, note.id, false)), 7);
                }
                break;
        }
    }

    private void settings() {
        LinearLayout panel = page("设置");
        TranscriptionMode mode = SyncJob.transcriptionMode(this);
        addAction(panel, button("转写方式 · " + mode.label, false, () -> open(Screen.TRANSCRIPTION)), 8);
        try {
            JSONObject snapshot = new CredentialStore(this).statusSnapshot();
            for (String service : new String[] {ServiceCredentials.GETNOTE, ServiceCredentials.XFYUN,
                    ServiceCredentials.XFYUN_MODEL, ServiceCredentials.XFYUN_STANDARD}) {
                String state = snapshot.optString(service);
                // Dedicated per-engine credentials are optional; list them only once configured.
                if (!ServiceCredentials.GETNOTE.equals(service) && !ServiceCredentials.XFYUN.equals(service)
                        && "unconfigured".equals(state)) {
                    continue;
                }
                text(panel, ServiceCredentials.label(service), 14, false, 7);
                text(panel, ServiceCredentials.statusLabel(state), 12, true, 0);
            }
        } catch (Exception error) {
            text(panel, "配置存储暂不可读取", 13, true, 12);
        }
        text(panel, "支持网页配置中心或电脑 ADB 配置", 11, true, 9);
        addAction(panel, button("网页配置中心", true, () -> startActivity(new Intent(this, ConfigHubActivity.class))), 8);
        boolean wifi = SyncJob.wifiOnly(this);
        addAction(panel, button("仅 Wi-Fi 同步 · " + (wifi ? "开" : "关"), false, () -> SyncJob.setWifiOnly(this, !wifi)), 8);
        text(panel, "原音位置\n" + WavFiles.DIRECTORY, 12, true, 8);
        addAction(panel, button("返回首页", false, () -> open(Screen.HOME)), 9);
    }

    private void transcriptionSettings() {
        LinearLayout panel = page("转写方式");
        TranscriptionMode selected = SyncJob.transcriptionMode(this);
        for (TranscriptionMode mode : TranscriptionMode.values()) {
            boolean active = selected == mode;
            Button choice = button(active ? mode.label + " · 当前" : mode.label, active, () -> {
                SyncJob.setTranscriptionMode(this, mode);
                open(Screen.SETTINGS);
            });
            LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(dp(146), dp(44));
            row.topMargin = dp(6);
            panel.addView(choice, row);
        }
    }

    private String status(VoiceNote note) {
        if (note.waitingForConfig) return "待配置";
        switch (note.phase) {
            case CAPTURING: return "录音中";
            case LOCAL_SAVE: return "待保存原音";
            case AUDIO_READY: return note.due == Long.MAX_VALUE ? "转写未完成" : networkStatus("等待转写");
            case UPLOAD_UNKNOWN: return SyncJob.isSending(note) ? "正在提交转写" : "转写待确认";
            case PROCESSING: return note.due == Long.MAX_VALUE ? "转写暂不可用" : networkStatus("转写中");
            case TEXT_READY: return note.due == Long.MAX_VALUE ? "同步失败" : networkStatus("等待同步");
            case NOTE_UNKNOWN: return SyncJob.isSending(note) ? "正在写入得到" : "同步待确认";
            case SYNCED: return "已同步";
            default: throw new AssertionError(note.phase);
        }
    }

    private String networkStatus(String connected) {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        Network active = manager.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : manager.getNetworkCapabilities(active);
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return "待联网";
        if (SyncJob.wifiOnly(this) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "等待 Wi-Fi";
        return connected;
    }

    private void play(VoiceNote note, int mark) {
        if (player != null) {
            try {
                if (mark >= 0) {
                    pendingSeek = mark;
                    if (playerReady) {
                        player.seekTo(mark, MediaPlayer.SEEK_CLOSEST);
                        player.start();
                    }
                } else if (playerReady && player.isPlaying()) player.pause();
                else if (playerReady) player.start();
                updatePlayer();
            } catch (IllegalStateException error) { playbackUnavailable(); }
            return;
        }
        playerFailure = "";
        MediaPlayer current = new MediaPlayer();
        player = current;
        pendingSeek = Math.max(0, mark);
        try {
            current.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            current.setDataSource(this, Uri.parse(note.uri));
            current.setOnPreparedListener(ready -> {
                if (player != ready) return;
                playerReady = true;
                if (pendingSeek > 0) ready.seekTo(pendingSeek, MediaPlayer.SEEK_CLOSEST);
                ready.start();
                updatePlayer();
            });
            current.setOnCompletionListener(completed -> {
                if (player == completed) {
                    completed.seekTo(0, MediaPlayer.SEEK_CLOSEST);
                    updatePlayer();
                }
            });
            current.setOnErrorListener((failed, what, extra) -> {
                if (player == failed) playbackUnavailable();
                return true;
            });
            current.prepareAsync();
        } catch (IOException | RuntimeException error) { playbackUnavailable(); }
    }

    private void playbackUnavailable() {
        releasePlayer();
        playerFailure = "无法播放此原音";
        handler.post(this::refresh);
    }

    private void updatePlayer() {
        if (player == null || !playerReady || playerPosition == null || playerControl == null) return;
        try {
            playerPosition.setText(VoiceNote.elapsed(player.getCurrentPosition()) + " / " + VoiceNote.elapsed(player.getDuration()));
            playerControl.setText(player.isPlaying() ? "暂停" : "播放原音");
        } catch (IllegalStateException error) { playbackUnavailable(); }
    }

    private void releasePlayer() {
        if (player != null) player.release();
        player = null;
        playerReady = false;
    }

    private void askClean(String id) {
        new AlertDialog.Builder(this).setTitle("清理本地原音？").setMessage("得到笔记、转写和打点会保留。")
                .setNegativeButton("取消", null).setPositiveButton("清理", (d, w) -> {
                    releasePlayer();
                    Context app = getApplicationContext();
                    LOCAL.execute(() -> {
                        try {
                            new NoteStore(app).cleanAudio(id);
                        } catch (IOException | RuntimeException error) {
                            runOnUiThread(() -> { playerFailure = "未能清理原音"; refresh(); });
                        }
                    });
                }).show();
    }

    private void retryLocal(String id) {
        Context app = getApplicationContext();
        LOCAL.execute(() -> {
            NoteStore store = new NoteStore(app);
            try {
                VoiceNote note = store.get(id);
                if (note.phase == VoiceNote.Phase.LOCAL_SAVE) publishRecovered(app, store, note);
            } catch (IOException ignored) { }
        });
    }

    private static void recover(Context app) {
        NoteStore store = new NoteStore(app);
        try {
            for (VoiceNote note : store.all()) {
                RecordingService.Capture active = RecordingService.active;
                if (active != null && active.note.id.equals(note.id)) continue;
                if (note.phase == VoiceNote.Phase.CAPTURING || note.phase == VoiceNote.Phase.LOCAL_SAVE) publishRecovered(app, store, note);
            }
        } catch (IOException error) {
            android.util.Log.w("WatchNote", "Could not recover recording drafts");
        }
    }

    private static void publishRecovered(Context app, NoteStore store, VoiceNote note) {
        try {
            if (WavFiles.publish(app, store, note)) SyncJob.kick(app);
        } catch (IOException | RuntimeException error) {
            note.phase = VoiceNote.Phase.LOCAL_SAVE;
            note.problem = "保存未完成，请检查存储后重试";
            try { store.save(note); } catch (IOException ignored) { }
        }
    }

    private void back() {
        if (screen == Screen.HOME) finish();
        else if (screen == Screen.DETAIL) open(detailFrom);
        else if (screen == Screen.TRANSCRIPTION) open(Screen.SETTINGS);
        else open(Screen.HOME);
    }

    @Override @SuppressWarnings("deprecation") public void onBackPressed() { back(); }
}
