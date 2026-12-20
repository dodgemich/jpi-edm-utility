package com.zerotreedelta.jpi.upload;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import java.util.ArrayList;
import java.util.List;

/**
 * Scrolling status shown on the home screen. Text without a newline continues the current line, so the serial
 * manager's waiting "~" ticks grow one line instead of filling the screen. Safe to call from any thread.
 */
final class StatusLog {

    private static final int MAX_LINES = 2000;

    private final List<String> lines = new ArrayList<>();
    private boolean lineOpen;
    private final MutableLiveData<List<String>> snapshot = new MutableLiveData<>(new ArrayList<>());

    LiveData<List<String>> lines() { return snapshot; }

    /** Raw text: "\n" ends a line, anything else is appended to the current one. */
    synchronized void append(String text) {
        if (text == null || text.isEmpty()) return;
        String[] parts = text.split("\n", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) lineOpen = false;
            if (parts[i].isEmpty()) {
                if (i > 0 && i < parts.length - 1) lines.add("");
                continue;
            }
            if (lineOpen && !lines.isEmpty()) lines.set(lines.size() - 1, lines.get(lines.size() - 1) + parts[i]);
            else lines.add(parts[i]);
            lineOpen = true;
        }
        if (text.endsWith("\n")) lineOpen = false;
        publish();
    }

    /** One complete line. */
    synchronized void line(String text) {
        lines.add(text == null ? "" : text);
        lineOpen = false;
        publish();
    }

    synchronized void clear() {
        lines.clear();
        lineOpen = false;
        publish();
    }

    private void publish() {
        while (lines.size() > MAX_LINES) lines.remove(0);
        snapshot.postValue(new ArrayList<>(lines));
    }
}
