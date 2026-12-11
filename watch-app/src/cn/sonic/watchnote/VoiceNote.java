package cn.sonic.watchnote;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class VoiceNote {
    enum Phase { CAPTURING, LOCAL_SAVE, AUDIO_READY, UPLOAD_UNKNOWN, PROCESSING, TEXT_READY, NOTE_UNKNOWN, SYNCED }

    private static final DateTimeFormatter DAY_MINUTE = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT);
    private static final DateTimeFormatter RECORDING_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    final String id;
    final long started;
    final String offset;
    final List<Long> marks = new ArrayList<>();
    Phase phase = Phase.CAPTURING;
    long duration;
    long bytes;
    String uri = "";
    String filename = "";
    String orderId = "";
    String orderNonce = "";
    boolean standardAsr;
    String asrAccount = "";
    String transcript = "";
    String getnoteAccount = "";
    String noteId = "";
    String cursor = "";
    String problem = "";
    boolean waitingForConfig;
    boolean audioRemoved;
    long due;
    int retries;

    VoiceNote() {
        OffsetDateTime now = OffsetDateTime.now();
        id = UUID.randomUUID().toString();
        started = now.toInstant().toEpochMilli();
        offset = now.getOffset().getId();
    }

    VoiceNote(JSONObject json) throws JSONException {
        id = json.getString("id");
        started = json.getLong("started");
        offset = json.getString("offset");
        phase = Phase.valueOf(json.getString("phase"));
        JSONArray entries = json.getJSONArray("marks");
        for (int i = 0; i < entries.length(); i++) marks.add(entries.getLong(i));
        duration = json.optLong("duration");
        bytes = json.optLong("bytes");
        uri = json.optString("uri");
        filename = json.optString("filename");
        orderId = json.optString("orderId");
        orderNonce = json.optString("orderNonce");
        standardAsr = json.optBoolean("standardAsr");
        asrAccount = json.optString("asrAccount");
        transcript = json.optString("transcript");
        getnoteAccount = json.optString("getnoteAccount");
        noteId = json.optString("noteId");
        cursor = json.optString("cursor");
        problem = json.optString("problem");
        waitingForConfig = json.optBoolean("waitingForConfig");
        audioRemoved = json.optBoolean("audioRemoved");
        due = json.optLong("due");
        retries = json.optInt("retries");
    }

    JSONObject toJson() throws JSONException {
        return new JSONObject().put("id", id).put("started", started).put("offset", offset)
                .put("marks", new JSONArray(marks)).put("phase", phase.name()).put("duration", duration)
                .put("bytes", bytes).put("uri", uri).put("filename", filename).put("orderId", orderId)
                .put("orderNonce", orderNonce).put("standardAsr", standardAsr).put("asrAccount", asrAccount).put("transcript", transcript)
                .put("getnoteAccount", getnoteAccount).put("noteId", noteId).put("cursor", cursor)
                .put("problem", problem).put("waitingForConfig", waitingForConfig).put("audioRemoved", audioRemoved)
                .put("due", due).put("retries", retries);
    }

    OffsetDateTime recordedAt() {
        return Instant.ofEpochMilli(started).atOffset(ZoneOffset.of(offset));
    }

    String dateLabel() {
        return DAY_MINUTE.format(recordedAt());
    }

    String title() {
        String first = transcript.trim().split("[。！？!?\r\n]", 2)[0].trim();
        if (first.isEmpty()) return "录音 " + dateLabel();
        int count = first.codePointCount(0, first.length());
        return count <= 32 ? first : first.substring(0, first.offsetByCodePoints(0, 32));
    }

    String marker() { return "手表记录编号 `" + id + "`"; }

    String markdown() {
        StringBuilder text = new StringBuilder("录制时间 ")
                .append(RECORDING_TIME.format(recordedAt()))
                .append("\n\n").append(transcript);
        if (!marks.isEmpty()) {
            text.append("\n\n**打点**\n");
            for (long mark : marks) text.append("\n- ").append(elapsed(mark));
        }
        return text.append("\n\n").append(marker()).toString();
    }

    static String elapsed(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        if (seconds >= 3600) return String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    void advance(Phase next) {
        phase = next;
        problem = "";
        due = 0;
        retries = 0;
        waitingForConfig = false;
    }

    boolean cloudQueued() {
        return phase == Phase.AUDIO_READY || phase == Phase.PROCESSING
                || phase == Phase.TEXT_READY || phase == Phase.NOTE_UNKNOWN;
    }
}
