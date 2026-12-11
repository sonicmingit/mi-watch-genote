package cn.sonic.watchnote;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class WavFiles {
    static final int SAMPLE_RATE = 16000;
    static final int BYTES_PER_SECOND = SAMPLE_RATE * 2;
    static final int HEADER_BYTES = 44;
    static final long MAX_PCM_BYTES = 480_000_000;
    static final String DIRECTORY = Environment.DIRECTORY_DOWNLOADS + "/getnote/";
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private WavFiles() {}

    static synchronized boolean publish(Context app, NoteStore store, VoiceNote note) throws IOException {
        File pcm = store.pcm(note);
        long length = pcm.length() & ~1L;
        if (length == 0 && note.uri.isEmpty()) {
            store.removeEmptyDraft(note);
            return false;
        }
        ContentResolver resolver = app.getContentResolver();
        if (length > 0) {
            note.duration = length * 1000 / BYTES_PER_SECOND;
            note.bytes = HEADER_BYTES + length;
            note.marks.removeIf(mark -> mark > note.duration);
        }
        note.advance(VoiceNote.Phase.LOCAL_SAVE);
        store.save(note);

        Uri destination = note.uri.isEmpty() ? null : Uri.parse(note.uri);
        Integer pending = destination == null ? null : pendingFlag(resolver, destination);
        if (pending != null && pending == 0) {
            finishIndex(store, resolver, note, pcm, destination);
            return true;
        }
        if (length == 0) throw new IOException("Recording draft is missing");

        if (pending == null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, uniqueName(store, note));
            values.put(MediaStore.Downloads.RELATIVE_PATH, DIRECTORY);
            values.put(MediaStore.Downloads.MIME_TYPE, "audio/wav");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            destination = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (destination == null) throw new IOException("Shared audio entry unavailable");
            note.uri = destination.toString();
            try {
                store.save(note);
            } catch (IOException | RuntimeException error) {
                resolver.delete(destination, null, null);
                throw error;
            }
        }

        try (FileInputStream source = new FileInputStream(pcm)) {
            ParcelFileDescriptor descriptor = resolver.openFileDescriptor(destination, "rwt");
            if (descriptor == null) throw new IOException("Cannot open shared audio output");
            try (ParcelFileDescriptor.AutoCloseOutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                output.write(wavHeader(length));
                long remaining = length;
                byte[] buffer = new byte[32768];
                while (remaining > 0) {
                    int count = source.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) throw new IOException("Recording draft ended early");
                    output.write(buffer, 0, count);
                    remaining -= count;
                }
                output.flush();
                output.getFD().sync();
            }
            ContentValues published = new ContentValues();
            published.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(destination, published, null, null) != 1) {
                throw new IOException("Shared audio publication failed");
            }
        } catch (IOException | RuntimeException error) {
            Integer state = pendingFlag(resolver, destination);
            if (state != null && state == 1 && resolver.delete(destination, null, null) == 1) {
                note.uri = "";
                store.save(note);
            }
            throw error;
        }
        finishIndex(store, resolver, note, pcm, destination);
        return true;
    }

    private static void finishIndex(NoteStore store, ContentResolver resolver, VoiceNote note, File pcm, Uri audio) throws IOException {
        try (Cursor cursor = resolver.query(audio, new String[] {MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE},
                null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.getLong(1) != note.bytes) {
                throw new IOException("Shared audio size did not match");
            }
            note.filename = cursor.getString(0);
        }
        note.advance(VoiceNote.Phase.AUDIO_READY);
        store.save(note);
        pcm.delete();
    }

    @SuppressWarnings("deprecation")
    private static Integer pendingFlag(ContentResolver resolver, Uri audio) {
        String[] columns = {MediaStore.Downloads.IS_PENDING};
        Bundle query = new Bundle();
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        try (Cursor cursor = Build.VERSION.SDK_INT >= 30 ? resolver.query(audio, columns, query, null)
                : resolver.query(MediaStore.setIncludePending(audio), columns, null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getInt(0) : null;
        }
    }

    private static String uniqueName(NoteStore store, VoiceNote note) throws IOException {
        String stem = FILE_STAMP.format(note.recordedAt());
        Set<String> used = new HashSet<>();
        for (VoiceNote item : store.all()) used.add(item.filename);
        String filename = stem + ".wav";
        for (int suffix = 2; used.contains(filename); suffix++) {
            filename = String.format(Locale.ROOT, "%s-%02d.wav", stem, suffix);
        }
        return filename;
    }

    static byte[] wavHeader(long pcmBytes) {
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt((int) (36 + pcmBytes));
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1);
        header.putShort((short) 1).putInt(SAMPLE_RATE).putInt(BYTES_PER_SECOND).putShort((short) 2).putShort((short) 16);
        return header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt((int) pcmBytes).array();
    }
}
