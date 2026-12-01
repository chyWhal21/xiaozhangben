package android.util

object Log {
    @JvmStatic fun w(tag: String, message: String, error: Throwable): Int = 0
}

object Base64 {
    const val NO_WRAP: Int = 2
    @JvmStatic fun encodeToString(bytes: ByteArray, flags: Int): String =
        java.util.Base64.getEncoder().encodeToString(bytes)
    @JvmStatic fun decode(value: String, flags: Int): ByteArray =
        java.util.Base64.getDecoder().decode(value)
}
