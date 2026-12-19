package android.content

/* HARNESS runtime shims: real android.jar is compile-only (no method bodies), so the JVM cannot load it. */
abstract class Context
open class ContextWrapper(base: Context?) : Context()
