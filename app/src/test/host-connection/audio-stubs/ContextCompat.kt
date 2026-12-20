package androidx.core.content
import android.content.Context
import android.content.Intent
object ContextCompat {
    fun startForegroundService(context: Context, intent: Intent) {
        context.startService(intent)
    }
}
