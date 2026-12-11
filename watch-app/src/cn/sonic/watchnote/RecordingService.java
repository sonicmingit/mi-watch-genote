package cn.sonic.watchnote;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import java.io.FileOutputStream;
import java.io.IOException;

public final class RecordingService extends Service {
    private static final String CHANNEL = "active_recording";
    private static final String STOP = "cn.sonic.watchnote.STOP_RECORDING";
    private static final int NOTIFICATION = 41;
    static volatile Capture active;
    static volatile String lastSaved = "";
    static volatile String lastProblem = "";

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            Capture capture = active;
            if (capture != null) capture.stopping = true;
            else stopSelf();
            return START_NOT_STICKY;
        }
        if (active != null) return START_NOT_STICKY;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("请先允许麦克风权限");
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } catch (RuntimeException failure) {
            fail("暂时无法启动录音");
            return START_NOT_STICKY;
        }
        Capture capture = new Capture();
        active = capture;
        lastSaved = "";
        lastProblem = "";
        NoteStore.notifyChanged(this);
        new Thread(() -> record(capture), "watchnote-record").start();
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "录音中", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent show = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, RecordingService.class).setAction(STOP);
        PendingIntent finish = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_watchnote)
                .setContentTitle("手表速记正在录音").setContentIntent(show).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "停止录音", finish).build()).build();
    }

    @SuppressLint("MissingPermission")
    private void record(Capture capture) {
        NoteStore store = new NoteStore(this);
        AudioRecord source = null;
        PowerManager.WakeLock awake = null;
        boolean indexed = false;
        try {
            int minimum = AudioRecord.getMinBufferSize(WavFiles.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IOException("Audio format unavailable");
            source = new AudioRecord(MediaRecorder.AudioSource.MIC, WavFiles.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 8192));
            if (source.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("Audio initialization failed");
            store.save(capture.note);
            indexed = true;
            PowerManager power = getSystemService(PowerManager.class);
            awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchnote:recording");
            awake.acquire();
            try (FileOutputStream output = new FileOutputStream(store.pcm(capture.note))) {
                if (!capture.stopping) {
                    source.startRecording();
                    if (source.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("Microphone unavailable");
                    capture.started = true;
                    vibrate(this, 35);
                    NoteStore.notifyChanged(this);
                    copyAudio(source, output, capture, store);
                }
            }
        } catch (IOException | RuntimeException error) {
            lastProblem = "录音中断";
            Log.w("WatchNote", "Recording interrupted: " + error.getClass().getSimpleName());
        } finally {
            capture.stopping = true;
            if (source != null) {
                try {
                    if (source.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) source.stop();
                } catch (IllegalStateException ignored) {
                    // The audio server may already have ended this recorder.
                } finally {
                    source.release();
                }
            }
            if (awake != null && awake.isHeld()) awake.release();
        }
        try {
            if (indexed && WavFiles.publish(this, store, capture.note)) {
                lastSaved = capture.note.id;
                SyncJob.kick(this);
            } else if (lastProblem.isEmpty()) {
                lastProblem = "录音太短，请重试";
            }
        } catch (IOException | RuntimeException error) {
            lastProblem = "原音暂未写入下载目录";
            Log.w("WatchNote", "Local publish failed: " + error.getClass().getSimpleName());
        } finally {
            active = null;
            NoteStore.notifyChanged(this);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private static void copyAudio(AudioRecord source, FileOutputStream output, Capture capture, NoteStore store) throws IOException {
        byte[] frame = new byte[2048];
        long flushed = SystemClock.elapsedRealtime();
        while (!capture.stopping && capture.bytes < WavFiles.MAX_PCM_BYTES) {
            int count = source.read(frame, 0, frame.length, AudioRecord.READ_BLOCKING);
            if (count < 0) throw new IOException("Microphone read failed");
            output.write(frame, 0, count);
            capture.bytes += count;
            synchronized (capture) {
                if (capture.writeMarks) {
                    store.save(capture.note);
                    capture.writeMarks = false;
                }
            }
            if (SystemClock.elapsedRealtime() - flushed >= 2000) {
                output.getFD().sync();
                flushed = SystemClock.elapsedRealtime();
            }
        }
        output.getFD().sync();
    }

    private void fail(String message) {
        lastProblem = message;
        NoteStore.notifyChanged(this);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (active != null) active.stopping = true;
        super.onDestroy();
    }

    static void vibrate(Context context, long millis) {
        Vibrator vibrator = context.getSystemService(Vibrator.class);
        if (vibrator != null && vibrator.hasVibrator()) vibrator.vibrate(VibrationEffect.createOneShot(millis, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    static final class Capture {
        final VoiceNote note = new VoiceNote();
        volatile long bytes;
        volatile boolean started;
        volatile boolean stopping;
        private boolean writeMarks;

        long elapsed() { return bytes * 1000 / WavFiles.BYTES_PER_SECOND; }

        synchronized boolean mark() {
            if (!started || stopping) return false;
            note.marks.add(elapsed());
            writeMarks = true;
            return true;
        }

        synchronized String markLabel() {
            int count = note.marks.size();
            return count == 0 ? "" : "打点 " + VoiceNote.elapsed(note.marks.get(count - 1)) + " · " + count + " 处";
        }
    }
}
