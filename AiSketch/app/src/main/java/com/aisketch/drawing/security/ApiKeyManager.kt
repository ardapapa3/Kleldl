package com.aisketch.drawing.security

/** Owns the Gemini API key lifecycle: save (encrypted), read, mask for display, delete. */
class ApiKeyManager(private val storage: SecureStorageManager) {

    fun hasKey(): Boolean = storage.contains(NAME) && !getKey().isNullOrEmpty()

    /** The plaintext key. Only pass it to the Gemini client; never log or display it. */
    fun getKey(): String? = storage.getString(NAME)

    @Throws(SecureStorageException::class)
    fun saveKey(key: String) = storage.putString(NAME, normalize(key))

    fun deleteKey() = storage.remove(NAME)

    /** e.g. "AIza••••••••••xyz9" — safe to show on screen. */
    fun maskedKey(): String? {
        val k = getKey() ?: return null
        if (k.length <= 8) return "••••••••"
        return k.take(4) + "••••••••••" + k.takeLast(4)
    }

    companion object {
        private const val NAME = "gemini_api_key"

        /** Removes whitespace/newlines that often sneak in when pasting. */
        fun normalize(raw: String): String = raw.filter { !it.isWhitespace() }

        /** Cheap local sanity check before spending a network call. Real validation is done by Google. */
        fun looksPlausible(raw: String): Boolean {
            val k = normalize(raw)
            return k.length in 20..256 && k.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        }
    }
}
