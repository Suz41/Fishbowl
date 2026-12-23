package com.fishbowl.app.diagnostics;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Explicit user export. The CSV files contain the same snapshot as report.json. */
public final class DiagnosticExport {
    private DiagnosticExport() {}

    public static File create(Context context) throws Exception {
        return createSelected(context, DiagnosticHistory.ALL_SECTIONS, null);
    }

    public static File createSelected(Context context, java.util.Set<String> sections,
                                      java.util.List<String> activeLines) throws Exception {
        File folder = new File(context.getCacheDir(), "diagnostic-exports");
        return writeArchive(context, folder, "Fishbowl-diagnostics-", sections, activeLines, 86_400_000L, 0);
    }

    /** Saves a permanent timestamped ZIP snapshot into app storage before resetting history. */
    public static File archiveBeforeReset(Context context) throws Exception {
        File root = context.getExternalFilesDir("bench-archives");
        if (root == null) root = new File(context.getNoBackupFilesDir(), "bench-archives");
        String stamp = new java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US)
                .format(new java.util.Date());
        return writeArchive(context, root, "Fishbowl-bench-" + stamp + "-",
                DiagnosticHistory.ALL_SECTIONS, PlaybackReportTracker.getActiveLiveLines(), 0L, 20);
    }

    private static File writeArchive(Context context, File folder, String prefix,
                                     java.util.Set<String> sections,
                                     java.util.List<String> activeLines,
                                     long pruneOlderThanMs, int maxKeepFiles) throws Exception {
        java.util.Set<String> sel = (sections == null || sections.isEmpty())
                ? DiagnosticHistory.ALL_SECTIONS : sections;
        String json = DiagnosticHistory.exportSelectedJson(context, sel);
        String textReport = DiagnosticHistory.buildSelectedReport(context, activeLines, sel);
        JSONObject report = new JSONObject(json);
        if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory())
            throw new java.io.IOException("Cannot create export directory");
        File[] old = folder.listFiles((dir, name) -> name.endsWith(".zip"));
        if (old != null) {
            if (pruneOlderThanMs > 0L) {
                for (File file : old) {
                    if (file.getName().startsWith("Fishbowl-diagnostics-")
                            && System.currentTimeMillis() - file.lastModified() > pruneOlderThanMs) file.delete();
                }
            } else if (maxKeepFiles > 0 && old.length >= maxKeepFiles) {
                java.util.Arrays.sort(old, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                for (int i = 0; i <= old.length - maxKeepFiles; i++) old[i].delete();
            }
        }
        File target = File.createTempFile(prefix, ".zip", folder);
        boolean success = false;
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(target))) {
            write(out, "report.txt", textReport);
            write(out, "report.json", json);
            for (String ring : new String[]{"events", "samples", "benchmarks", "reports"}) {
                if (report.has(ring)) {
                    write(out, ring + ".csv", csv(report.getJSONArray(ring)));
                }
            }
            success = true;
        } finally {
            if (!success) target.delete();
        }
        return target;
    }

    private static void write(ZipOutputStream out, String name, String body) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        out.write(body.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static void flatten(JSONObject value, String prefix, Map<String, String> result) {
        java.util.Iterator<String> keys = value.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object member = value.opt(key);
            String name = prefix + key;
            if (member instanceof JSONObject) flatten((JSONObject) member, name + ".", result);
            else result.put(name, member == null || member == JSONObject.NULL ? "" : member.toString());
        }
    }

    static String cell(String value) {
        // Prevent spreadsheet formula execution on text fields (even device-controlled metadata).
        if (value != null && !value.isEmpty() && "=+@-\t\r".indexOf(value.charAt(0)) >= 0
                && !value.matches("-\\d+(?:\\.\\d+)?")) value = "'" + value;
        return "\"" + (value == null ? "" : value.replace("\"", "\"\"")) + "\"";
    }

    static String csv(JSONArray rows) {
        Set<String> columns = new LinkedHashSet<>();
        java.util.List<Map<String, String>> parsed = new java.util.ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.optJSONObject(i);
            if (item == null) continue;
            Map<String, String> flat = new LinkedHashMap<>();
            flatten(item, "", flat);
            columns.addAll(flat.keySet());
            parsed.add(flat);
        }
        StringBuilder body = new StringBuilder();
        appendRow(body, columns);
        for (Map<String, String> row : parsed) {
            java.util.List<String> values = new java.util.ArrayList<>();
            for (String key : columns) values.add(row.get(key));
            appendRow(body, values);
        }
        return body.toString();
    }

    private static void appendRow(StringBuilder body, Iterable<String> values) {
        boolean first = true;
        for (String value : values) {
            if (!first) body.append(',');
            body.append(cell(value));
            first = false;
        }
        body.append("\r\n");
    }
}
