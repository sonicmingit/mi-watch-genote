package cn.sonic.watchnote;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

final class NoteStore {
    static final String CHANGED = "cn.sonic.watchnote.NOTES_CHANGED";
    private static final Object LOCK = new Object();
    private final Context app;
    private final File directory;

    NoteStore(Context context) {
        app = context.getApplicationContext();
        directory = new File(app.getNoBackupFilesDir(), "recordings");
    }

    File pcm(VoiceNote note) { return new File(directory, note.id + ".pcm"); }

    VoiceNote get(String id) throws IOException {
        if (id == null || !id.matches("[0-9a-f-]{36}")) throw new IOException("Invalid recording ID");
        synchronized (LOCK) {
            return load(new File(directory, id + ".json"));
        }
    }

    List<VoiceNote> all() throws IOException {
        synchronized (LOCK) {
            List<VoiceNote> notes = new ArrayList<>();
            File[] entries = directory.listFiles((parent, name) -> name.endsWith(".json"));
            if (entries != null) {
                for (File entry : entries) notes.add(load(entry));
            }
            notes.sort(Comparator.comparingLong((VoiceNote note) -> note.started).reversed());
            return notes;
        }
    }

    void save(VoiceNote note) throws IOException {
        synchronized (LOCK) {
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Recording storage unavailable");
            AtomicFile file = new AtomicFile(new File(directory, note.id + ".json"));
            byte[] data;
            try {
                data = note.toJson().toString().getBytes(StandardCharsets.UTF_8);
            } catch (JSONException error) {
                throw new IOException(error);
            }
            FileOutputStream output = file.startWrite();
            try {
                output.write(data);
                output.getFD().sync();
            } catch (IOException | RuntimeException error) {
                file.failWrite(output);
                throw error;
            }
            file.finishWrite(output);
            if (!java.util.Arrays.equals(data, file.readFully())) throw new IOException("Recording index not committed");
        }
        notifyChanged(app);
    }

    void removeEmptyDraft(VoiceNote note) {
        synchronized (LOCK) {
            new AtomicFile(new File(directory, note.id + ".json")).delete();
            pcm(note).delete();
        }
        notifyChanged(app);
    }

    void cleanAudio(String id) throws IOException {
        synchronized (LOCK) {
            VoiceNote note = get(id);
            if (note.phase != VoiceNote.Phase.SYNCED || note.audioRemoved || note.uri.isEmpty()) return;
            ContentResolver resolver = app.getContentResolver();
            resolver.delete(Uri.parse(note.uri), null, null);
            note.audioRemoved = true;
            note.uri = "";
            save(note);
        }
    }

    private static VoiceNote load(File entry) throws IOException {
        try {
            return new VoiceNote(new JSONObject(new String(new AtomicFile(entry).readFully(), StandardCharsets.UTF_8)));
        } catch (JSONException | IllegalArgumentException error) {
            throw new IOException("Recording index is invalid", error);
        }
    }

    static void notifyChanged(Context context) {
        context.sendBroadcast(new Intent(CHANGED).setPackage(context.getPackageName()));
    }
}
