package androidx.core.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context

/* HARNESS-ONLY compile stub for androidx.core NotificationCompat (surface used + hardening calls added in the audit). */
class NotificationCompat private constructor() {
    class Builder(context: Context, channelId: String) {
        fun setSmallIcon(icon: Int): Builder = this
        fun setContentTitle(title: CharSequence?): Builder = this
        fun setContentText(text: CharSequence?): Builder = this
        fun setOngoing(ongoing: Boolean): Builder = this
        fun setOnlyAlertOnce(v: Boolean): Builder = this
        fun setPriority(pri: Int): Builder = this
        fun setCategory(category: String?): Builder = this
        fun setVisibility(v: Int): Builder = this
        fun setForegroundServiceBehavior(behavior: Int): Builder = this
        fun setContentIntent(intent: PendingIntent?): Builder = this
        fun addAction(icon: Int, title: CharSequence?, intent: PendingIntent?): Builder = this
        fun build(): Notification = throw UnsupportedOperationException("harness stub")
    }
    companion object {
        const val PRIORITY_HIGH = 1
        const val PRIORITY_LOW = -1
        const val CATEGORY_SERVICE = "service"
        const val CATEGORY_STATUS = "status"
        const val VISIBILITY_PUBLIC = 1
        const val FOREGROUND_SERVICE_IMMEDIATE = 1
    }
}
