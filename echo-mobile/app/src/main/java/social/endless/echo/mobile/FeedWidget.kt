package social.endless.echo.mobile

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException

/** The newest public posts and polls on the home screen. */
class FeedWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WorkManager.getInstance(context).enqueueUniqueWork("widget", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WidgetWorker>().setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build())
    }
}

class WidgetWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val hidden = context.getSharedPreferences("echo-mobile-settings", Context.MODE_PRIVATE).getStringSet("hidden-people", emptySet()).orEmpty()
        val entries = try {
            withContext(Dispatchers.IO) { fetchFeed(null) }.entries.filter { it.authorId !in hidden }
        } catch (_: IOException) {
            return if (runAttemptCount < 3) Result.retry() else Result.failure()
        } catch (_: JSONException) {
            return Result.failure()
        }
        val views = RemoteViews(context.packageName, R.layout.widget_feed)
        views.setOnClickPendingIntent(R.id.heading, open(context, echoUri("app", "feed")))
        views.setOnClickPendingIntent(R.id.create, open(context, echoUri("app", "create")))
        views.setTextViewText(R.id.status, "No posts yet")
        views.setViewVisibility(R.id.status, if (entries.isEmpty()) View.VISIBLE else View.GONE)
        rows.forEachIndexed { index, (row, title, note) ->
            val entry = entries.getOrNull(index)
            views.setViewVisibility(row, if (entry == null) View.GONE else View.VISIBLE)
            if (entry == null) return@forEachIndexed
            views.setTextViewText(title, entry.title.ifBlank { entry.body }.take(160))
            // An absolute time, because the widget is not redrawn every minute.
            val time = android.text.format.DateUtils.formatDateTime(context, entry.createdAt,
                android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_ALL)
            views.setTextViewText(note, (if (entry.kind == "poll") "Poll" else "Post") + " · " + time)
            views.setOnClickPendingIntent(row, open(context, echoUri(entry.kind, entry.id)))
        }
        AppWidgetManager.getInstance(context).updateAppWidget(ComponentName(context, FeedWidget::class.java), views)
        return Result.success()
    }

    private fun open(context: Context, link: Uri): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(Intent.ACTION_VIEW, link, context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private companion object {
        val rows = listOf(
            Triple(R.id.row1, R.id.title1, R.id.note1), Triple(R.id.row2, R.id.title2, R.id.note2),
            Triple(R.id.row3, R.id.title3, R.id.note3), Triple(R.id.row4, R.id.title4, R.id.note4),
        )
    }
}
