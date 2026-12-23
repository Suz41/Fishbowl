package com.fishbowl.app.core;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.Map;

/** Canonical library search paths for the bundled native runtime. */
public final class NativeRuntimeEnvironment {
    private NativeRuntimeEnvironment() {}

    public static String libraryPath(File prefix, String inherited, boolean ffmpegFirst) {
        String generic = new File(prefix, "lib").getAbsolutePath();
        String ffmpeg = new File(prefix, "opt/jellyfin/lib").getAbsolutePath();
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        paths.add(ffmpegFirst ? ffmpeg : generic);
        paths.add(ffmpegFirst ? generic : ffmpeg);
        if (inherited != null) {
            for (String entry : inherited.split(":")) {
                // Empty entries would search the working directory.
                if (!entry.isEmpty()) paths.add(entry);
            }
        }
        StringBuilder joined = new StringBuilder();
        for (String path : paths) {
            if (joined.length() > 0) joined.append(':');
            joined.append(path);
        }
        return joined.toString();
    }

    public static void apply(Map<String, String> env, File prefix, boolean ffmpegFirst) {
        env.put("LD_LIBRARY_PATH", libraryPath(prefix, env.get("LD_LIBRARY_PATH"), ffmpegFirst));
    }
}
