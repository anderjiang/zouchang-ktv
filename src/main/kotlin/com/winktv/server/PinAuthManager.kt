package com.winktv.server

import com.winktv.data.settings.KtvSettingsStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** 區網 PIN 的短期 bearer token；具備分 IP 暴力破解指數退避保護與活躍 Token 數量上限。 */
class PinAuthManager(
    private val settingsStore: KtvSettingsStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class ClientAttemptState(
        var failures: Int = 0,
        var lockouts: Int = 0,
        var lockedUntilMs: Long = 0L,
        var lastSeenMs: Long = 0L
    )

    private val tokens = ConcurrentHashMap<String, Long>()
    private val random = SecureRandom()
    private val authLock = Any()
    private val clientStates = HashMap<String, ClientAttemptState>()

    fun pinEnabled(): Boolean = validPin(currentPin())

    fun setPin(pin: String?) {
        val clean = pin?.trim().orEmpty()
        require(clean.isEmpty() || validPin(clean)) { "PIN 必須為 4 位數字" }
        settingsStore.saveLanPin(clean)
        invalidateTokens()
    }

    fun invalidateTokens() {
        tokens.clear()
        synchronized(authLock) {
            clientStates.clear()
        }
    }

    fun authenticate(pin: String?, clientKey: String = "global"): String? {
        val expected = currentPin()
        if (!validPin(expected)) return issueToken()
        val now = clockMs()
        val key = clientKey.trim().ifEmpty { "global" }
        synchronized(authLock) {
            pruneClientStatesLocked(now)
            val st = clientStates.getOrPut(key) { ClientAttemptState(lastSeenMs = now) }
            st.lastSeenMs = now
            if (now < st.lockedUntilMs) {
                throw SecurityException("PIN 嘗試過於頻繁，請稍候再試")
            }
            val matched = pin != null &&
                MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), pin.toByteArray(Charsets.UTF_8))
            if (!matched) {
                st.failures++
                if (st.failures >= MAX_FAILED_ATTEMPTS) {
                    st.lockouts++
                    val shift = (st.lockouts - 1).coerceAtMost(6)
                    val durationMs = minOf(MAX_LOCKOUT_DURATION_MS, LOCKOUT_DURATION_MS * (1L shl shift))
                    st.lockedUntilMs = now + durationMs
                    st.failures = 0
                }
                return null
            }
            clientStates.remove(key)
        }
        return issueToken()
    }

    private fun pruneClientStatesLocked(now: Long) {
        val iter = clientStates.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.lastSeenMs > CLIENT_STATE_IDLE_MS && now >= entry.value.lockedUntilMs) {
                iter.remove()
            }
        }
        while (clientStates.size >= MAX_TRACKED_CLIENTS) {
            val oldestKey = clientStates.entries.minByOrNull { it.value.lastSeenMs }?.key ?: break
            clientStates.remove(oldestKey)
        }
    }

    fun allowed(token: String?): Boolean {
        if (!pinEnabled()) return true
        if (token.isNullOrBlank()) return false
        val expiry = tokens[token] ?: return false
        if (expiry < clockMs()) {
            tokens.remove(token)
            return false
        }
        return true
    }

    private fun currentPin(): String = settingsStore.load().lanPin

    private fun issueToken(): String {
        val now = clockMs()
        tokens.entries.removeIf { it.value < now }
        while (tokens.size >= MAX_ACTIVE_TOKENS) {
            val oldestKey = tokens.entries.minByOrNull { it.value }?.key ?: break
            tokens.remove(oldestKey)
        }
        val bytes = ByteArray(32).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        tokens[token] = now + TOKEN_LIFETIME_MS
        return token
    }

    private fun validPin(pin: String?) = pin != null && pin.matches(PIN_REGEX)

    companion object {
        private val PIN_REGEX = Regex("^[0-9]{4}$")
        private const val TOKEN_LIFETIME_MS = 12 * 60 * 60 * 1000L
        internal const val MAX_ACTIVE_TOKENS = 128
        internal const val MAX_FAILED_ATTEMPTS = 5
        internal const val LOCKOUT_DURATION_MS = 5_000L
        internal const val MAX_LOCKOUT_DURATION_MS = 300_000L
        internal const val MAX_TRACKED_CLIENTS = 512
        private const val CLIENT_STATE_IDLE_MS = 30 * 60 * 1_000L
    }
}
