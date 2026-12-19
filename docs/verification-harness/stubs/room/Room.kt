package androidx.room

/* HARNESS-ONLY annotation stand-ins so entity/DAO sources compile on the plain JVM (real Room runs in Gradle). */
@Target(AnnotationTarget.CLASS) annotation class Entity(val tableName: String = "")
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER) annotation class PrimaryKey(val autoGenerate: Boolean = false)
@Target(AnnotationTarget.CLASS) annotation class Dao
@Target(AnnotationTarget.FUNCTION) annotation class Query(val value: String)
@Target(AnnotationTarget.FUNCTION) annotation class Insert(val onConflict: Int = 3)
object OnConflictStrategy { const val REPLACE = 1; const val ABORT = 3; const val IGNORE = 5 }

@Target(AnnotationTarget.CLASS) annotation class Database(val entities: Array<kotlin.reflect.KClass<*>>, val version: Int, val exportSchema: Boolean = true)
abstract class RoomDatabase
object Room {
    class Builder<T : RoomDatabase> { fun build(): T = throw UnsupportedOperationException("harness stub") }
    fun <T : RoomDatabase> databaseBuilder(context: android.content.Context, klass: Class<T>, name: String): Builder<T> = Builder()
}
