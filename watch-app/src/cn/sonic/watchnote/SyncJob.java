package cn.sonic.watchnote;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.util.Log;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;

public final class SyncJob extends JobService {
    private static final int JOB_ID = 4102;
    private static final String STANDARD_ACCOUNT = "xfyunStandardAccount";
    private static final String TRANSCRIPTION_MODE = "transcriptionMode";
    private static final String AUTH_RECOVERY_APPLIED = "xfyunAuthRecoveryV025";
    private static final long NO_RETRY = Long.MAX_VALUE;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static volatile Run current;
    private static volatile String sending = "";
    private static long scheduledFor = -1;
    private static boolean scheduledWifi;

    static boolean wifiOnly(Context context) {
        return context.getSharedPreferences("settings", MODE_PRIVATE).getBoolean("wifiOnly", false);
    }

    static boolean isSending(VoiceNote note) { return note.id.equals(sending); }

    static TranscriptionMode transcriptionMode(Context context) {
        return TranscriptionMode.fromPreference(context.getSharedPreferences("settings", MODE_PRIVATE)
                .getString(TRANSCRIPTION_MODE, ""));
    }

    static void setTranscriptionMode(Context context, TranscriptionMode mode) {
        // Choosing a mode again also forgets the automatic standard-version preference,
        // so 自动 tries the large model first after the account gains model access.
        context.getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putString(TRANSCRIPTION_MODE, mode.name()).remove(STANDARD_ACCOUNT).apply();
        kick(context);
    }

    static void setWifiOnly(Context context, boolean enabled) {
        context.getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("wifiOnly", enabled).apply();
        kick(context);
        NoteStore.notifyChanged(context);
    }

    static void kick(Context context) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> schedule(app));
    }

    static void configurationChanged(Context context) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            NoteStore store = new NoteStore(app);
            try {
                for (VoiceNote note : store.all()) {
                    if (note.waitingForConfig) {
                        note.waitingForConfig = false;
                        note.problem = "";
                        note.due = 0;
                        note.retries = 0;
                        store.save(note);
                    }
                }
            } catch (IOException error) {
                Log.w("WatchNote", "Configuration queue refresh failed");
            }
            schedule(app);
            NoteStore.notifyChanged(app);
        });
    }

    static void retry(Context context, String id, boolean retryUpload) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            NoteStore store = new NoteStore(app);
            try {
                VoiceNote note = store.get(id);
                if (note.phase == VoiceNote.Phase.UPLOAD_UNKNOWN && retryUpload) note.advance(VoiceNote.Phase.AUDIO_READY);
                if (note.cloudQueued()) {
                    if (note.phase == VoiceNote.Phase.NOTE_UNKNOWN) note.cursor = "";
                    note.retries = 0;
                    note.due = 0;
                    note.problem = "";
                    note.waitingForConfig = false;
                    store.save(note);
                }
            } catch (IOException error) {
                Log.w("WatchNote", "Could not schedule recording retry");
            }
            schedule(app);
        });
    }

    private static void schedule(Context app) {
        if (current != null) return;
        JobScheduler scheduler = app.getSystemService(JobScheduler.class);
        try {
            long earliest = NO_RETRY;
            NoteStore store = new NoteStore(app);
            SharedPreferences settings = app.getSharedPreferences("settings", MODE_PRIVATE);
            boolean recoverOldRejections = !settings.getBoolean(AUTH_RECOVERY_APPLIED, false);
            for (VoiceNote note : store.all()) {
                if (recoverOldRejections && note.phase == VoiceNote.Phase.AUDIO_READY && note.waitingForConfig
                        && note.orderId.isEmpty() && !note.standardAsr
                        && (VoiceApis.LEGACY_UNKNOWN_KEY.equals(note.problem) || VoiceApis.LEGACY_BAD_SIGNATURE.equals(note.problem))) {
                    note.advance(VoiceNote.Phase.AUDIO_READY);
                    store.save(note);
                }
                if (note.cloudQueued()) earliest = Math.min(earliest, note.due);
            }
            if (recoverOldRejections) settings.edit().putBoolean(AUTH_RECOVERY_APPLIED, true).apply();
            if (earliest == NO_RETRY) {
                if (scheduler.getPendingJob(JOB_ID) != null) scheduler.cancel(JOB_ID);
                scheduledFor = -1;
                return;
            }
            boolean wifi = wifiOnly(app);
            if (earliest == scheduledFor && wifi == scheduledWifi && scheduler.getPendingJob(JOB_ID) != null) return;
            NetworkRequest.Builder network = new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            if (wifi) network.addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
            JobInfo.Builder job = new JobInfo.Builder(JOB_ID, new ComponentName(app, SyncJob.class))
                    .setPersisted(true).setRequiredNetwork(network.build());
            long delay = earliest - System.currentTimeMillis();
            if (delay > 0) job.setMinimumLatency(delay);
            if (scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS) {
                scheduledFor = earliest;
                scheduledWifi = wifi;
            } else {
                Log.w("WatchNote", "Sync job schedule was declined");
            }
        } catch (IOException | RuntimeException error) {
            Log.w("WatchNote", "Sync schedule failed: " + error.getClass().getSimpleName());
        }
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        Run run = new Run(parameters);
        current = run;
        WORKER.execute(() -> execute(run));
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        Run run = current;
        if (run != null && run.parameters.getJobId() == parameters.getJobId()) run.stopped = true;
        return true;
    }

    private void execute(Run run) {
        scheduledFor = -1;
        NoteStore store = new NoteStore(this);
        CredentialStore credentials = new CredentialStore(this);
        Network network = run.parameters.getNetwork();
        VoiceApis apis = new VoiceApis(new CloudHttp(network, () -> run.stopped || !allowed(network)));
        boolean retry = false;
        try {
            if (!allowed(network)) {
                retry = true;
                return;
            }
            for (int i = 0; i < 8 && !run.stopped && allowed(network); i++) {
                VoiceNote note = nextDue(store.all());
                if (note == null) break;
                dispatch(store, credentials, apis, note);
            }
        } catch (IOException | RuntimeException error) {
            retry = true;
            Log.w("WatchNote", "Sync interrupted: " + error.getClass().getSimpleName());
        } finally {
            final boolean reschedule = retry;
            new android.os.Handler(getMainLooper()).post(() -> {
                if (current == run) current = null;
                if (!run.stopped) {
                    jobFinished(run.parameters, reschedule);
                    if (!reschedule) kick(this);
                }
                NoteStore.notifyChanged(this);
            });
        }
    }

    boolean allowed(Network network) {
        if (network == null) return false;
        NetworkCapabilities capabilities = getSystemService(ConnectivityManager.class).getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && (!wifiOnly(this) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
    }

    private static VoiceNote nextDue(List<VoiceNote> notes) {
        long now = System.currentTimeMillis();
        VoiceNote next = null;
        for (VoiceNote note : notes) {
            if (note.cloudQueued() && note.due <= now && (next == null || note.started < next.started)) next = note;
        }
        return next;
    }

    private void dispatch(NoteStore store, CredentialStore credentials, VoiceApis api, VoiceNote note) throws IOException {
        VoiceNote.Phase source = note.phase;
        try {
            switch (source) {
                case AUDIO_READY: {
                    TranscriptionMode mode = transcriptionMode(this);
                    CredentialStore.Account model = mode == TranscriptionMode.STANDARD ? null
                            : credentials.xfyunAccount(false, "");
                    CredentialStore.Account standard = mode == TranscriptionMode.MODEL ? null
                            : credentials.xfyunAccount(true, "");
                    if (mode == TranscriptionMode.MODEL && model == null) throw missing(TranscriptionMode.MODEL.label);
                    if (mode == TranscriptionMode.STANDARD && standard == null) throw missing(TranscriptionMode.STANDARD.label);
                    if (model == null && standard == null) throw missing("讯飞转写");
                    boolean useStandard = model == null || (mode == TranscriptionMode.AUTO && standard != null
                            && model.id.equals(standard.id) && standard.id.equals(
                            getSharedPreferences("settings", MODE_PRIVATE).getString(STANDARD_ACCOUNT, "")));
                    CredentialStore.Account account = useStandard ? standard : model;
                    note.orderNonce = VoiceApis.nonce();
                    note.asrAccount = account.id;
                    note.standardAsr = useStandard;
                    note.phase = VoiceNote.Phase.UPLOAD_UNKNOWN;
                    note.problem = "";
                    sending = note.id;
                    store.save(note);
                    VoiceApis.Order order;
                    try {
                        order = api.upload(getContentResolver(), note, account);
                    } catch (VoiceApis.Failure rejected) {
                        // Only 自动 may switch, and only after the model explicitly rejected the key before any order.
                        if (rejected.kind != VoiceApis.Kind.MODEL_AUTH_REJECTED || mode != TranscriptionMode.AUTO
                                || standard == null) {
                            throw rejected;
                        }
                        note.asrAccount = standard.id;
                        note.standardAsr = true;
                        store.save(note);
                        order = api.upload(getContentResolver(), note, standard);
                    }
                    note.orderId = order.id;
                    note.advance(VoiceNote.Phase.PROCESSING);
                    note.due = System.currentTimeMillis() + Math.min(60_000, Math.max(8000, order.estimate));
                    break;
                }
                case PROCESSING: {
                    CredentialStore.Account account = credentials.xfyunAccount(note.standardAsr, note.asrAccount);
                    if (account == null) throw new VoiceApis.Failure(VoiceApis.Kind.CONFIG, "请恢复此记录使用的"
                            + (note.standardAsr ? TranscriptionMode.STANDARD : TranscriptionMode.MODEL).label + "凭据", 0);
                    String text = api.transcript(note, account);
                    if (text == null) {
                        note.problem = "";
                        note.due = System.currentTimeMillis() + 15_000;
                    } else {
                        credentials.promoteXfyun(account);
                        note.transcript = text;
                        note.advance(VoiceNote.Phase.TEXT_READY);
                    }
                    break;
                }
                case TEXT_READY: {
                    CredentialStore.Account account = require(credentials, ServiceCredentials.GETNOTE, "");
                    note.getnoteAccount = account.id;
                    note.cursor = "";
                    note.phase = VoiceNote.Phase.NOTE_UNKNOWN;
                    note.problem = "";
                    note.due = System.currentTimeMillis() + 15_000;
                    sending = note.id;
                    store.save(note);
                    note.noteId = api.saveNote(note, account);
                    note.advance(VoiceNote.Phase.SYNCED);
                    break;
                }
                case NOTE_UNKNOWN: {
                    CredentialStore.Account account = require(credentials, ServiceCredentials.GETNOTE, note.getnoteAccount);
                    VoiceApis.Page page = api.find(note, account);
                    if (!page.id.isEmpty()) {
                        note.noteId = page.id;
                        note.advance(VoiceNote.Phase.SYNCED);
                    } else if (!page.next.isEmpty()) {
                        note.cursor = page.next;
                        note.problem = "正在核对得到笔记";
                        note.due = System.currentTimeMillis() + 1000;
                    } else if (note.retries < 2) {
                        note.cursor = "";
                        note.due = System.currentTimeMillis() + 60_000;
                        note.retries++;
                    } else {
                        block(note, "未找到对应笔记，可稍后核对", false);
                        note.cursor = "";
                    }
                    break;
                }
                default:
                    return;
            }
        } catch (VoiceApis.Failure failure) {
            onFailure(note, source, failure);
        } catch (FileNotFoundException missing) {
            note.phase = source;
            block(note, "本地原音已不可用", false);
        } catch (IOException | JSONException | GeneralSecurityException | RuntimeException failure) {
            if (source != note.phase) {
                unknown(note);
            } else {
                postpone(note, "暂时无法完成，请检查网络或配置", 0);
            }
            Log.w("WatchNote", "Sync " + source.name() + " paused: " + failure.getClass().getSimpleName());
        } finally {
            sending = "";
        }
        store.save(note);
        if (source == VoiceNote.Phase.AUDIO_READY && note.phase == VoiceNote.Phase.PROCESSING && note.standardAsr) {
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString(STANDARD_ACCOUNT, note.asrAccount).apply();
            Log.i("WatchNote", "Xfyun standard accepted an audio order");
        }
    }

    private static CredentialStore.Account require(CredentialStore credentials, String service, String account)
            throws GeneralSecurityException, JSONException, IOException, VoiceApis.Failure {
        CredentialStore.Account found = credentials.account(service, account);
        if (found == null) {
            String label = ServiceCredentials.label(service);
            throw new VoiceApis.Failure(VoiceApis.Kind.CONFIG,
                    account.isEmpty() ? "请先配置" + label : "请恢复此记录使用的" + label + "凭据", 0);
        }
        return found;
    }

    private static VoiceApis.Failure missing(String label) {
        return new VoiceApis.Failure(VoiceApis.Kind.CONFIG, "请先配置" + label, 0);
    }

    private static void onFailure(VoiceNote note, VoiceNote.Phase source, VoiceApis.Failure failure) {
        if (failure.kind == VoiceApis.Kind.UNKNOWN) {
            unknown(note);
            if (source == VoiceNote.Phase.AUDIO_READY && !failure.getMessage().isEmpty()) {
                note.problem = failure.getMessage() + "，收件未确认";
            }
            return;
        }
        note.phase = source;
        switch (failure.kind) {
            case CONFIG:
            case MODEL_AUTH_REJECTED: block(note, failure.getMessage(), true); break;
            case REJECTED: block(note, failure.getMessage(), false); break;
            case ORDER_FAILED:
                note.advance(VoiceNote.Phase.AUDIO_READY);
                block(note, failure.getMessage(), false);
                break;
            case PENDING:
                note.problem = "";
                note.due = System.currentTimeMillis() + 15_000;
                break;
            case RETRY: postpone(note, failure.getMessage(), failure.retryMillis); break;
            default: throw new AssertionError(failure.kind);
        }
    }

    private static void unknown(VoiceNote note) {
        note.waitingForConfig = false;
        if (note.phase == VoiceNote.Phase.NOTE_UNKNOWN) {
            note.problem = "写入结果待核对";
            note.due = System.currentTimeMillis() + 15_000;
        } else {
            block(note, "讯飞未确认收件，重新提交可能消耗额度", false);
        }
    }

    private static void block(VoiceNote note, String message, boolean configuration) {
        note.problem = message;
        note.waitingForConfig = configuration;
        note.due = NO_RETRY;
    }

    private static void postpone(VoiceNote note, String message, long delay) {
        note.problem = message;
        note.retries++;
        if (note.retries >= 6) block(note, message, false);
        else note.due = System.currentTimeMillis() + Math.max(delay, 15_000L << (note.retries - 1));
    }

    private static final class Run {
        final JobParameters parameters;
        volatile boolean stopped;
        Run(JobParameters parameters) { this.parameters = parameters; }
    }
}
