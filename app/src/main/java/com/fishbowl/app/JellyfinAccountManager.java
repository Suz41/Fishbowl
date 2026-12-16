package com.fishbowl.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Environment;
import android.util.Log;

import com.fishbowl.app.core.AppPaths;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Manages Jellyfin user account inspection, password security state verification,
 * and service identity and port security mappings.
 */
public final class JellyfinAccountManager {

    private static final String TAG = "JellyfinAccountManager";

    public static class JellyfinUser {
        public final String id;
        public final String username;
        public final boolean hasPassword;
        public final String passwordHash;
        public final String knownPlaintextPassword;
        public final boolean isAdmin;
        public final String lastLoginDate;
        public final String lastActivityDate;
        public final int invalidLoginAttempts;

        public JellyfinUser(String id, String username, boolean hasPassword, String passwordHash,
                            String knownPlaintextPassword, boolean isAdmin,
                            String lastLoginDate, String lastActivityDate, int invalidLoginAttempts) {
            this.id = id != null ? id : "";
            this.username = username != null ? username : "";
            this.hasPassword = hasPassword;
            this.passwordHash = passwordHash != null ? passwordHash : "";
            this.knownPlaintextPassword = knownPlaintextPassword != null ? knownPlaintextPassword : "";
            this.isAdmin = isAdmin;
            this.lastLoginDate = lastLoginDate != null ? lastLoginDate : "Never";
            this.lastActivityDate = lastActivityDate != null ? lastActivityDate : "Never";
            this.invalidLoginAttempts = invalidLoginAttempts;
        }

        public String getSecurityStatusLabel() {
            return hasPassword ? "Password Set (Secure Hash)" : "No Password Set (Blank / Unlocked)";
        }

        public String getRoleLabel() {
            return isAdmin ? "Administrator" : "Standard User";
        }
    }

    public static class ServiceSecurityMapping {
        public final String id;
        public final String displayName;
        public final int port;
        public final String roleDescription;
        public final String authMechanism;
        public final boolean isPublicExposed;

        public ServiceSecurityMapping(String id, String displayName, int port,
                                      String roleDescription, String authMechanism, boolean isPublicExposed) {
            this.id = id;
            this.displayName = displayName;
            this.port = port;
            this.roleDescription = roleDescription;
            this.authMechanism = authMechanism;
            this.isPublicExposed = isPublicExposed;
        }
    }

    public enum AdminSetupState {
        NO_DATABASE,
        NEEDS_SETUP,
        ADMIN_CONFIGURED
    }

    private static volatile boolean bypassProcessGuardForTesting = false;

    static void setBypassProcessGuardForTesting(boolean bypass) {
        bypassProcessGuardForTesting = bypass;
    }

    private JellyfinAccountManager() {}

    /**
     * Resolves strictly the live internal Jellyfin SQLite database for safe write mutations.
     */
    public static File getLiveDatabaseFile() {
        return AppPaths.getJellyfinDbFile();
    }

    /**
     * Resolves the Jellyfin SQLite database for read-only inspection (falling back to backups).
     */
    public static File getJellyfinDatabaseFile() {
        File internal = getLiveDatabaseFile();
        if (internal.exists() && internal.canRead()) {
            return internal;
        }
        File mirrored = new File(MediaStorageManager.DEFAULT_MEDIA_ROOT, "data/jellyfin.db");
        if (mirrored.exists() && mirrored.canRead()) {
            return mirrored;
        }
        File legacyMirrored = new File(Environment.getExternalStorageDirectory(), "Fishbowl/data/jellyfin.db");
        if (legacyMirrored.exists() && legacyMirrored.canRead()) {
            return legacyMirrored;
        }
        File backupCore = new File(MediaStorageManager.DEFAULT_MEDIA_ROOT, "Backups/auto_jellyfin_backup.db");
        if (backupCore.exists() && backupCore.canRead()) {
            return backupCore;
        }
        File backupDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FishBowl_Backups/auto_jellyfin_backup.db");
        if (backupDir.exists() && backupDir.canRead()) {
            return backupDir;
        }
        return internal;
    }

    /**
     * Detects whether initial Jellyfin server admin setup has been completed without
     * mutating credentials or modifying the database.
     */
    public static AdminSetupState detectAdminSetupState() {
        File dbFile = getLiveDatabaseFile();
        if (!dbFile.exists() || !dbFile.canRead()) {
            return AdminSetupState.NO_DATABASE;
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            executePragmaIgnoreError(db, "PRAGMA busy_timeout = 2000;");
            try (Cursor c = db.rawQuery(
                    "SELECT COUNT(*) FROM Permissions WHERE (Kind = 0 OR Kind = 'IsAdministrator') AND Value = 1",
                    null)) {
                if (c != null && c.moveToFirst() && c.getInt(0) > 0) {
                    return AdminSetupState.ADMIN_CONFIGURED;
                }
            }
            return AdminSetupState.NEEDS_SETUP;
        } catch (Throwable t) {
            Log.w(TAG, "detectAdminSetupState check failed: " + t.getMessage());
            return AdminSetupState.NEEDS_SETUP;
        } finally {
            if (db != null) {
                try { db.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static boolean isAdminConfigured() {
        return detectAdminSetupState() == AdminSetupState.ADMIN_CONFIGURED;
    }

    /**
     * Inspects registered Jellyfin users directly from the SQLite database.
     */
    public static List<JellyfinUser> getRegisteredUsers(Context context) {
        File dbFile = getJellyfinDatabaseFile();
        if (!dbFile.exists() || !dbFile.canRead()) {
            return Collections.emptyList();
        }

        List<JellyfinUser> users = new ArrayList<>();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            executePragmaIgnoreError(db, "PRAGMA busy_timeout = 2000;");

            String query = "SELECT Id, Username, Password, LastLoginDate, LastActivityDate, InvalidLoginAttemptCount FROM Users";
            try (Cursor cursor = db.rawQuery(query, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    do {
                        String id = cursor.getString(0);
                        String username = cursor.getString(1);
                        String password = cursor.getString(2);
                        String lastLogin = cursor.getString(3);
                        String lastActivity = cursor.getString(4);
                        int invalidAttempts = cursor.getInt(5);

                        boolean hasPassword = password != null && !password.trim().isEmpty();
                        boolean isAdmin = false;

                        // Query Permissions table for Administrator status
                        try (Cursor permCursor = db.rawQuery(
                                "SELECT Value FROM Permissions WHERE UserId = ? AND (Kind = 0 OR Kind = 'IsAdministrator')",
                                new String[]{id})) {
                            if (permCursor != null && permCursor.moveToFirst()) {
                                isAdmin = permCursor.getInt(0) == 1;
                            }
                        } catch (Throwable ignored) {}

                        String knownPlain = null;
                        if (!hasPassword) {
                            // Database has no password (e.g. user reset via Forgot Password PIN on Web client).
                            removeKnownPassword(context, username);
                        } else if (context != null) {
                            String candidate = getKnownPassword(context, username);
                            if (candidate != null) {
                                if (verifyPasswordHash(candidate, password)) {
                                    knownPlain = candidate;
                                } else if (isRecognizedPbkdf2Hash(password)) {
                                    // Password was changed or reset in Web client; cached plaintext is stale
                                    removeKnownPassword(context, username);
                                }
                            }
                        }

                        users.add(new JellyfinUser(id, username, hasPassword, password, knownPlain, isAdmin, lastLogin, lastActivity, invalidAttempts));
                    } while (cursor.moveToNext());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read Jellyfin users from db: " + t.getMessage());
        } finally {
            if (db != null) {
                try { db.close(); } catch (Throwable ignored) {}
            }
        }

        return users;
    }

    static boolean isRecognizedPbkdf2Hash(String storedHash) {
        return storedHash != null && storedHash.trim().startsWith("$PBKDF2-SHA512$");
    }

    /**
     * Verifies if a given plaintext password matches a PBKDF2-SHA512 hash from jellyfin.db.
     */
    public static boolean verifyPasswordHash(String plainPassword, String storedHash) {
        if (plainPassword == null || storedHash == null || storedHash.trim().isEmpty()) return false;
        try {
            String[] parts = storedHash.trim().split("\\$");
            // Format: $PBKDF2-SHA512$iterations=210000$<saltHex>$<hashHex> or $PBKDF2-SHA512$210000$<saltHex>$<hashHex>
            if (parts.length < 5 || !"PBKDF2-SHA512".equals(parts[1])) return false;
            String iterPart = parts[2];
            int iterations = 210000;
            if (iterPart.startsWith("iterations=")) {
                iterations = Integer.parseInt(iterPart.substring("iterations=".length()));
            } else if (!iterPart.isEmpty()) {
                iterations = Integer.parseInt(iterPart);
            }
            if (iterations < 1 || iterations > 10_000_000) {
                return false;
            }
            byte[] salt = hexToBytes(parts[3]);
            byte[] expectedHash = hexToBytes(parts[4]);
            if (salt.length == 0 || expectedHash.length == 0) {
                return false;
            }

            javax.crypto.SecretKeyFactory skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512");
            javax.crypto.spec.PBEKeySpec spec = new javax.crypto.spec.PBEKeySpec(plainPassword.toCharArray(), salt, iterations, expectedHash.length * 8);
            byte[] computedHash = skf.generateSecret(spec).getEncoded();
            return java.security.MessageDigest.isEqual(expectedHash, computedHash);
        } catch (Throwable t) {
            Log.w(TAG, "verifyPasswordHash failed: " + t.getMessage());
            return false;
        }
    }

    private static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() % 2) != 0) return new byte[0];
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                return new byte[0];
            }
            data[i / 2] = (byte) ((hi << 4) + lo);
        }
        return data;
    }

    private static final String PREF_KNOWN_PASSWORDS = "fishbowl_jellyfin_known_passwords";
    private static final String PREF_SECURE_CREDENTIALS = "fishbowl_jellyfin_secure_credentials";

    /**
     * Retrieves the decrypted password for a given username using Android Keystore.
     * Automatically migrates and purges legacy plaintext entries from ordinary SharedPreferences.
     */
    public static String getKnownPassword(Context context, String username) {
        if (context == null || username == null) return null;
        String key = username.trim().toLowerCase(Locale.ROOT);
        try {
            // 1. Check encrypted credentials
            String encrypted = context.getSharedPreferences(PREF_SECURE_CREDENTIALS, Context.MODE_PRIVATE)
                    .getString(key, null);
            if (encrypted != null && !encrypted.isEmpty()) {
                String decrypted = com.fishbowl.app.security.FishbowlKeystoreCrypto.decrypt(context, encrypted);
                if (decrypted != null) {
                    return decrypted;
                }
            }

            // 2. Legacy migration check: if legacy plaintext entry exists, migrate it to Keystore encryption
            SharedPreferences legacyPrefs = context.getSharedPreferences(PREF_KNOWN_PASSWORDS, Context.MODE_PRIVATE);
            String legacyPlain = legacyPrefs.getString(key, null);
            if (legacyPlain != null && !legacyPlain.isEmpty()) {
                storeKnownPassword(context, username, legacyPlain);
                legacyPrefs.edit().remove(key).apply();
                return legacyPlain;
            }
        } catch (Throwable t) {
            Log.w(TAG, "getKnownPassword error: " + t.getMessage());
        }
        return null;
    }

    /**
     * Encrypts and stores the password using hardware-backed Android Keystore AES-256-GCM.
     * Purges any unencrypted legacy plaintext entries immediately.
     */
    public static void storeKnownPassword(Context context, String username, String plainPassword) {
        if (context == null || username == null || plainPassword == null || plainPassword.isEmpty()) return;
        String key = username.trim().toLowerCase(Locale.ROOT);
        try {
            String encrypted = com.fishbowl.app.security.FishbowlKeystoreCrypto.encrypt(context, plainPassword);
            if (encrypted != null) {
                context.getSharedPreferences(PREF_SECURE_CREDENTIALS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(key, encrypted)
                        .apply();
            }
            // Ensure no plaintext remains in legacy prefs
            context.getSharedPreferences(PREF_KNOWN_PASSWORDS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(key)
                    .apply();
        } catch (Throwable t) {
            Log.e(TAG, "storeKnownPassword error: " + t.getMessage());
        }
    }

    public static void removeKnownPassword(Context context, String username) {
        if (context == null || username == null) return;
        String key = username.trim().toLowerCase(Locale.ROOT);
        try {
            context.getSharedPreferences(PREF_SECURE_CREDENTIALS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(key)
                    .apply();
            context.getSharedPreferences(PREF_KNOWN_PASSWORDS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(key)
                    .apply();
        } catch (Throwable ignored) {}
    }

    /**
     * Purges all cached encrypted credentials from device storage.
     */
    public static void purgeAllKnownPasswords(Context context) {
        if (context == null) return;
        try {
            context.getSharedPreferences(PREF_SECURE_CREDENTIALS, Context.MODE_PRIVATE).edit().clear().apply();
            context.getSharedPreferences(PREF_KNOWN_PASSWORDS, Context.MODE_PRIVATE).edit().clear().apply();
        } catch (Throwable ignored) {}
    }

    public static String hashJellyfinPassword(String password) {
        if (password == null) return null;
        try {
            java.security.SecureRandom rng = new java.security.SecureRandom();
            byte[] salt = new byte[16];
            rng.nextBytes(salt);
            javax.crypto.SecretKeyFactory skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512");
            javax.crypto.spec.PBEKeySpec spec = new javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 210000, 512);
            byte[] hash = skf.generateSecret(spec).getEncoded();
            return String.format(Locale.ROOT, "$PBKDF2-SHA512$iterations=210000$%s$%s", bytesToHex(salt), bytesToHex(hash));
        } catch (Throwable t) {
            Log.e(TAG, "PBKDF2-SHA512 generation failed: " + t.getMessage(), t);
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02X", b));
        }
        return sb.toString();
    }

    private static boolean isLiveDatabaseWriteBlocked() {
        if (bypassProcessGuardForTesting) return false;
        try {
            JellyfinController jc = JellyfinController.getInstance();
            if (jc != null && jc.isProcessActive()) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            if (BackupRestoreManager.isJellyfinProcessRunning()) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            return com.fishbowl.app.process.ProcessPortHelper.isPortOccupied(8096, 200);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void executePragmaIgnoreError(SQLiteDatabase db, String sql) {
        if (db == null) return;
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c != null) {
                c.moveToFirst();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean updatePasswordInDatabase(Context context, String username, String newPassword) {
        if (username == null || username.trim().isEmpty()) return false;
        if (isLiveDatabaseWriteBlocked()) {
            Log.w(TAG, "Refusing direct SQLite password mutation while Jellyfin server is running.");
            return false;
        }
        File dbFile = getLiveDatabaseFile();
        if (!dbFile.exists() || !dbFile.canWrite()) {
            return false;
        }

        String trimmedUser = username.trim();
        String trimmedPass = (newPassword != null) ? newPassword.trim() : "";
        String hash = null;
        if (!trimmedPass.isEmpty()) {
            hash = hashJellyfinPassword(trimmedPass);
            if (hash == null) return false;
        }

        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS
            );
            executePragmaIgnoreError(db, "PRAGMA busy_timeout = 3000;");
            db.beginTransaction();
            int updated;
            try {
                ContentValues cv = new ContentValues();
                if (hash != null) {
                    cv.put("Password", hash);
                } else {
                    cv.putNull("Password");
                }
                cv.put("MustUpdatePassword", 0);
                cv.put("InvalidLoginAttemptCount", 0);
                updated = db.update("Users", cv, "Username = ?", new String[]{trimmedUser});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }

            if (updated > 0) {
                executePragmaIgnoreError(db, "PRAGMA wal_checkpoint(TRUNCATE);");
                if (hash != null) {
                    Log.i(TAG, "Direct password set successful for user: " + trimmedUser);
                    storeKnownPassword(context, trimmedUser, trimmedPass);
                } else {
                    Log.i(TAG, "Direct blank-password reset successful for user: " + trimmedUser);
                    removeKnownPassword(context, trimmedUser);
                }
                if (context != null) {
                    BackupRestoreManager.autoBackupJellyfinDatabase(context);
                }
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed direct password mutation: " + t.getMessage(), t);
        } finally {
            if (db != null) {
                try { db.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    /**
     * Sets a user's password directly in jellyfin.db using PBKDF2-SHA512 and caches the known plaintext.
     */
    public static boolean setPassword(Context context, String username, String newPassword) {
        return updatePasswordInDatabase(context, username, newPassword);
    }

    /**
     * Emergency password reset tool: resets user's password directly to empty/blank.
     */
    public static boolean resetPasswordToBlank(Context context, String username) {
        return updatePasswordInDatabase(context, username, null);
    }

    /**
     * Returns the Jellyfin service security mapping.
     */
    public static List<ServiceSecurityMapping> getServiceSecurityMappings() {
        List<ServiceSecurityMapping> list = new ArrayList<>();
        list.add(new ServiceSecurityMapping("jellyfin", "Jellyfin Media Server", 8096, "Core Media Engine, Streaming & Transcoding", "Jellyfin User Account / Tokens", true));
        return list;
    }
}
