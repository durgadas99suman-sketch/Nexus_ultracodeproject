package androidx.datastore.preferences.core

import androidx.datastore.core.DataStore

abstract class Preferences {
    class Key<T>(val name: String)
    abstract operator fun <T> get(key: Key<T>): T?
}
class MutablePreferences : Preferences() {
    override operator fun <T> get(key: Key<T>): T? = null
    operator fun <T> set(key: Key<T>, value: T) {}
}
fun booleanPreferencesKey(name: String) = Preferences.Key<Boolean>(name)
fun stringPreferencesKey(name: String) = Preferences.Key<String>(name)
fun floatPreferencesKey(name: String) = Preferences.Key<Float>(name)
suspend fun DataStore<Preferences>.edit(transform: suspend (MutablePreferences) -> Unit): Preferences {
    val p = MutablePreferences(); transform(p); return p
}
