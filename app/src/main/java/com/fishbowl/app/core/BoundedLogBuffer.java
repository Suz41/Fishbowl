package com.fishbowl.app.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

/** Recent in-memory log tail. Disk logs are independent and never deleted by eviction. */
public final class BoundedLogBuffer {
    private final Deque<String> lines = new ArrayDeque<>();
    private final int maxLines;
    private final int maxChars;
    private final int maxLineChars;
    private int chars;

    public BoundedLogBuffer(int maxLines, int maxChars, int maxLineChars) {
        if (maxLines <= 0 || maxChars <= 1 || maxLineChars <= 0) throw new IllegalArgumentException();
        this.maxLines = maxLines;
        this.maxChars = maxChars;
        this.maxLineChars = Math.min(maxLineChars, maxChars - 1);
    }

    public synchronized void add(String line) {
        if (line == null) return;
        String bounded = line.length() > maxLineChars
                ? line.substring(0, maxLineChars) : line;
        lines.addLast(bounded);
        chars += bounded.length() + 1;
        while (lines.size() > maxLines || chars > maxChars) {
            chars -= lines.removeFirst().length() + 1;
        }
    }

    public synchronized void clear() { lines.clear(); chars = 0; }
    public synchronized int size() { return lines.size(); }
    public synchronized int charCount() { return chars; }

    public synchronized String tail(int count) {
        int keep = Math.max(0, Math.min(count, lines.size()));
        if (keep == 0) return "";
        StringBuilder result = new StringBuilder();
        Iterator<String> iterator = lines.iterator();
        for (int skip = lines.size() - keep; skip > 0; skip--) iterator.next();
        while (iterator.hasNext()) result.append(iterator.next()).append('\n');
        return result.toString();
    }
}
