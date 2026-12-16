package com.fishbowl.app.security

import android.content.Context
import com.fishbowl.app.JellyfinAccountManager
import com.fishbowl.app.JellyfinController
import com.fishbowl.app.process.ProcessPortHelper
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Kotlin security manager providing logical Jellyfin user credential access,
 * service identity mapping ("which ID is what"), and zombie process port conflict resolution.
 */
object FishbowlSecurityManager {

    data class JellyfinUserRecord(
        val username: String,
        val hasPassword: Boolean,
        val storedHash: String?,
        val knownPlaintextPassword: String?,
        val isAdmin: Boolean,
        val lastLoginDate: String?,
        val lastActivityDate: String?,
        val invalidLoginAttempts: Int
    )

    data class ServiceSecurityProfile(
        val serviceId: String,
        val displayName: String,
        val defaultPort: Int,
        val defaultPath: String,
        val authMode: String,
        val roleDescription: String
    )

    data class ZombiePortStatus(
        val port: Int,
        val serviceId: String,
        val serviceName: String,
        val isOccupied: Boolean,
        val isManagedOnline: Boolean,
        val isZombieConflict: Boolean
    )

    private val SERVICE_PROFILES = listOf(
        ServiceSecurityProfile(
            serviceId = "jellyfin",
            displayName = "Jellyfin Media Server",
            defaultPort = 8096,
            defaultPath = "/web/",
            authMode = "Direct Database Auth (Salted Hash)",
            roleDescription = "Core media streaming engine and library catalog"
        )
    )

    /**
     * Queries registered Jellyfin accounts from SQLite database.
     */
    @JvmStatic
    fun getRegisteredUsers(context: Context): List<JellyfinUserRecord> {
        val rawUsers = JellyfinAccountManager.getRegisteredUsers(context)
        return rawUsers.map { u ->
            JellyfinUserRecord(
                username = u.username,
                hasPassword = u.hasPassword,
                storedHash = u.passwordHash,
                knownPlaintextPassword = u.knownPlaintextPassword,
                isAdmin = u.isAdmin,
                lastLoginDate = u.lastLoginDate,
                lastActivityDate = u.lastActivityDate,
                invalidLoginAttempts = u.invalidLoginAttempts
            )
        }
    }

    /**
     * Resets a Jellyfin account's password to blank directly in the database.
     */
    @JvmStatic
    fun resetPasswordToBlank(context: Context, username: String): Boolean {
        return JellyfinAccountManager.resetPasswordToBlank(context, username)
    }

    /**
     * Sets a user's password directly in the database using standard PBKDF2-SHA512
     * and caches known password for in-app reveal.
     */
    @JvmStatic
    fun setPassword(context: Context, username: String, newPassword: String): Boolean {
        return JellyfinAccountManager.setPassword(context, username, newPassword)
    }

    /**
     * Retrieves any locally known/cached plaintext password for a Jellyfin user.
     */
    @JvmStatic
    fun getKnownPassword(context: Context, username: String): String? {
        return JellyfinAccountManager.getKnownPassword(context, username)
    }

    @JvmStatic
    fun storeKnownPassword(context: Context, username: String, plainPassword: String) {
        JellyfinAccountManager.storeKnownPassword(context, username, plainPassword)
    }

    @JvmStatic
    fun verifyPasswordHash(plainPassword: String, storedHash: String): Boolean {
        return JellyfinAccountManager.verifyPasswordHash(plainPassword, storedHash)
    }

    /**
     * Returns the full list of service security profiles explaining which ID is what.
     */
    @JvmStatic
    fun getServiceProfiles(): List<ServiceSecurityProfile> = SERVICE_PROFILES

    /**
     * Probes Jellyfin service port 8096 to identify whether it is occupied by an unmanaged process.
     */
    @JvmStatic
    fun auditPorts(context: Context): List<ZombiePortStatus> {
        val jc = JellyfinController.getInstance()

        return SERVICE_PROFILES.map { profile ->
            val isManagedOnline = jc != null && jc.isRunning

            var canBind = false
            try {
                ServerSocket().use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress("127.0.0.1", profile.defaultPort))
                    canBind = true
                }
            } catch (_: Throwable) {
                canBind = false
            }

            var isOccupied = !canBind
            var isZombieConflict = isOccupied && !isManagedOnline

            if (isZombieConflict) {
                try {
                    val killed = ProcessPortHelper.reclaimPort(profile.defaultPort)
                    if (killed) {
                        isOccupied = false
                        isZombieConflict = false
                    }
                } catch (_: Throwable) {}
            }

            ZombiePortStatus(
                port = profile.defaultPort,
                serviceId = profile.serviceId,
                serviceName = profile.displayName,
                isOccupied = isOccupied,
                isManagedOnline = isManagedOnline,
                isZombieConflict = isZombieConflict
            )
        }
    }

    /**
     * Terminates any unmanaged background process locking Jellyfin port 8096.
     */
    @JvmStatic
    fun reclaimAllZombiePorts(context: Context): Int {
        val jc = JellyfinController.getInstance()
        if (jc != null && jc.isRunning) return 0
        if (ProcessPortHelper.isPortOccupied(ProcessPortHelper.JELLYFIN_PORT) &&
            ProcessPortHelper.reclaimJellyfinPort()
        ) {
            return 1
        }
        return 0
    }
}
