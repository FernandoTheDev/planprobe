package com.kilocode.planprobe;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Small append-only diagnostic log kept in internal storage.
 *
 * <p>The file is capped so it can never grow without bound on a device that is
 * left running for weeks. Writes are synchronized because the UI thread, the
 * scanner worker and the broadcast receiver all produce entries.</p>
 */
public final class LogStore {
    private static final String TAG = "PlanProbe";
    private static final String FILE_NAME = "planprobe.log";
    private static final long MAX_BYTES = 256L * 1024L;
    private static final int MAX_LINES = 600;
    private static final Object LOCK = new Object();
    private static volatile LogStore instance;

    private final File file;
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private final SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private final Deque<String> memory = new ArrayDeque<>();

    private LogStore(Context context) {
        this.file = new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
        loadTail();
    }

    public static LogStore get(Context context) {
        LogStore local = instance;
        if (local == null) {
            synchronized (LOCK) {
                local = instance;
                if (local == null) {
                    local = new LogStore(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    public void info(String message) {
        write("I", message);
    }

    public void warn(String message) {
        write("W", message);
    }

    public void error(String message) {
        write("E", message);
    }

    private void write(String level, String message) {
        String line = clock.format(new Date()) + " " + level + "  " + message;
        Log.println(level.equals("E") ? Log.ERROR : level.equals("W") ? Log.WARN : Log.INFO, TAG, message);
        synchronized (LOCK) {
            memory.addLast(line);
            while (memory.size() > MAX_LINES) memory.removeFirst();
            try {
                trimIfNeeded();
                FileOutputStream out = new FileOutputStream(file, true);
                try {
                    out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
            } catch (IOException ignored) {
                // Logging must never break the feature that is being logged.
            }
        }
    }

    private void trimIfNeeded() throws IOException {
        if (!file.exists() || file.length() < MAX_BYTES) return;
        List<String> lines = readLines(file, MAX_LINES / 2);
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            StringBuilder sb = new StringBuilder();
            for (String line : lines) sb.append(line).append('\n');
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }

    private void loadTail() {
        List<String> lines = readLines(file, MAX_LINES);
        synchronized (LOCK) {
            memory.clear();
            memory.addAll(lines);
        }
    }

    public List<String> tail(int maxLines) {
        synchronized (LOCK) {
            int skip = Math.max(0, memory.size() - maxLines);
            List<String> out = new ArrayList<>(Math.min(maxLines, memory.size()));
            int index = 0;
            for (String line : memory) {
                if (index++ >= skip) out.add(line);
            }
            return out;
        }
    }

    public String tailText(int maxLines) {
        StringBuilder sb = new StringBuilder();
        for (String line : tail(maxLines)) sb.append(line).append('\n');
        return sb.toString().trim();
    }

    public String exportText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Plan Probe diagnostic log\n");
        sb.append("generated: ").append(stamp.format(new Date())).append("\n");
        sb.append("----------------------------------------\n");
        sb.append(tailText(MAX_LINES));
        return sb.toString();
    }

    public void clear() {
        synchronized (LOCK) {
            memory.clear();
            try {
                new RandomAccessFile(file, "rw").setLength(0);
            } catch (IOException ignored) {
            }
        }
    }

    public File file() {
        return file;
    }

    private static List<String> readLines(File source, int maxLines) {
        List<String> lines = new ArrayList<>();
        if (!source.exists()) return lines;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(source), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (lines.size() > maxLines * 2) {
                    lines.subList(0, lines.size() - maxLines).clear();
                }
            }
        } catch (IOException ignored) {
        }
        if (lines.size() > maxLines) {
            return new ArrayList<>(lines.subList(lines.size() - maxLines, lines.size()));
        }
        return lines;
    }
}
