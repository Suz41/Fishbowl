package com.fishbowl.app;

import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * Chooses the address Jellyfin's TMDB plugin calls.
 *
 * Some networks silently drop api.themoviedb.org, so api.tmdb.org is used instead. A request that
 * hangs matters more than it looks: Jellyfin treats the resulting timeout as a cancelled scan and
 * never reads the episodes of the show. A name that fails at once is logged and skipped, and the
 * files are still listed from their names, so that is what we use when TMDB only hangs.
 */
final class TmdbHost {
    private static final String TAG = "TmdbHost";

    static final String ORIGINAL = "api.themoviedb.org";
    static final String ALTERNATE = "api.tmdb.org";
    static final String FAIL_FAST = "tmdb.invalid"; // RFC 2606: never resolves

    private static final String PROVIDERS_DLL = "lib/jellyfin/MediaBrowser.Providers.dll";
    private static final int CONNECT_TIMEOUT_MS = 5000;

    private TmdbHost() {}

    /** Call before Jellyfin starts, off the main thread. */
    static void apply(File prefixDir) {
        File dll = new File(prefixDir, PROVIDERS_DLL);
        if (!dll.isFile()) return;
        String host = hangs(ALTERNATE) ? FAIL_FAST : ALTERNATE;
        try {
            if (setHost(dll, host)) {
                Log.i(TAG, "Jellyfin TMDB address set to " + host);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not set the TMDB address: " + t.getMessage());
        }
    }

    /** True only when connecting times out; other failures are already fast. */
    private static boolean hangs(String host) {
        boolean timedOut = false;
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(address, 443), CONNECT_TIMEOUT_MS);
                    return false;
                } catch (SocketTimeoutException e) {
                    timedOut = true;
                } catch (IOException ignored) {
                    // refused or unreachable: try the next address
                }
                if (timedOut) break;
            }
        } catch (Exception e) {
            Log.d(TAG, "TMDB check skipped: " + e.getMessage());
        }
        return timedOut;
    }

    /**
     * Rewrites the host literal in the assembly. A .NET string literal is stored as its byte length,
     * UTF-16 text and a zero flag byte; every host here fits in the space of the original one.
     *
     * @return true if the file changed
     */
    static boolean setHost(File dll, String host) throws IOException {
        byte[] data = read(dll);
        byte[] slot = literal(host);
        for (String known : new String[]{ORIGINAL, ALTERNATE, FAIL_FAST}) {
            int at = indexOf(data, literal(known));
            if (at < 0) continue;
            if (known.equals(host)) return false;
            System.arraycopy(slot, 0, data, at, slot.length);
            File tmp = new File(dll.getParentFile(), "." + dll.getName() + ".tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (!tmp.renameTo(dll) && !(dll.delete() && tmp.renameTo(dll))) {
                throw new IOException("Could not replace " + dll);
            }
            return true;
        }
        Log.w(TAG, "No TMDB address found in " + dll.getName());
        return false;
    }

    // java.nio.file needs API 26, and the app supports older versions
    private static byte[] read(File file) throws IOException {
        byte[] data = new byte[(int) file.length()];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(data);
        }
        return data;
    }

    /** The literal for a host, padded with zeros to the size of the original one. */
    static byte[] literal(String host) {
        byte[] text = host.getBytes(StandardCharsets.UTF_16LE);
        byte[] slot = new byte[ORIGINAL.length() * 2 + 2];
        slot[0] = (byte) (text.length + 1);
        System.arraycopy(text, 0, slot, 1, text.length);
        return slot;
    }

    private static int indexOf(byte[] data, byte[] wanted) {
        outer:
        for (int i = 0; i <= data.length - wanted.length; i++) {
            for (int j = 0; j < wanted.length; j++) {
                if (data[i + j] != wanted[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}