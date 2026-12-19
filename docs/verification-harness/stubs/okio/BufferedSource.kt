package okio

/** Harness stub of the okio API subset used by the app (real okio comes from Gradle in CI). */
interface BufferedSource : java.io.Closeable {
    fun exhausted(): Boolean
    fun readUtf8Line(): String?
}
