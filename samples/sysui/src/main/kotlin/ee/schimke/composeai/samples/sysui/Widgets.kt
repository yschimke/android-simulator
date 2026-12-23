package ee.schimke.composeai.samples.sysui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

private fun Context.openApp(): PendingIntent =
  PendingIntent.getActivity(
    this,
    0,
    Intent(this, MainActivity::class.java),
    PendingIntent.FLAG_IMMUTABLE,
  )

/** 2×1: the next task, or how many are left when its settings say so. */
class TodayWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    ids.forEach { update(context, manager, it) }
  }

  companion object {
    private fun settings(context: Context) =
      context.getSharedPreferences("today_widget", Context.MODE_PRIVATE)

    fun showsCount(context: Context, id: Int) = settings(context).getBoolean("count_$id", false)

    fun setShowsCount(context: Context, id: Int, shows: Boolean) =
      settings(context).edit().putBoolean("count_$id", shows).apply()

    fun update(context: Context, manager: AppWidgetManager, id: Int) {
      val views =
        RemoteViews(context.packageName, R.layout.today_widget).apply {
          val left = "${MainActivity.TASKS.size} left today"
          val next = MainActivity.TASKS.first()
          setTextViewText(R.id.title, if (showsCount(context, id)) left else next)
          setTextViewText(R.id.count, if (showsCount(context, id)) next else left)
          setOnClickPendingIntent(android.R.id.background, context.openApp())
        }
      manager.updateAppWidget(id, views)
    }
  }
}

/** 4×2, resizable: the tasks as a list of check boxes, and a button to add one. */
class ListWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    val views =
      RemoteViews(context.packageName, R.layout.list_widget).apply {
        setOnClickPendingIntent(R.id.add, context.openApp())
        if (Build.VERSION.SDK_INT >= 31) {
          val items = RemoteViews.RemoteCollectionItems.Builder()
          MainActivity.TASKS.forEachIndexed { i, task ->
            items.addItem(
              i.toLong(),
              RemoteViews(context.packageName, R.layout.list_item).apply {
                setTextViewText(R.id.item, task)
                setCompoundButtonChecked(R.id.item, i == 0)
              },
            )
          }
          setRemoteAdapter(R.id.list, items.setViewTypeCount(1).build())
        }
      }
    ids.forEach { manager.updateAppWidget(it, views) }
  }
}

/** 3×1, resizable: how many days of the week are done. */
class ProgressWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    val views = views(context, done = 4)
    ids.forEach { manager.updateAppWidget(it, views) }
  }

  companion object {
    private fun views(context: Context, done: Int) =
      RemoteViews(context.packageName, R.layout.progress_widget).apply {
        setTextViewText(R.id.label, "This week: $done of 7 days")
        setProgressBar(R.id.progress, 7, done, false)
      }

    /** The picker's generated preview (API 35): the widget as it would show today. */
    fun publishPreview(context: Context) {
      if (Build.VERSION.SDK_INT < 35) return
      context
        .getSystemService(AppWidgetManager::class.java)
        .setWidgetPreview(
          android.content.ComponentName(context, ProgressWidget::class.java),
          android.appwidget.AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN,
          views(context, done = 5),
        )
    }
  }
}
