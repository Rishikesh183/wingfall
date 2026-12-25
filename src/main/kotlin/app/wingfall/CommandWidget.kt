package app.wingfall

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.widget.RemoteViews

// The Home screen widget. A button only picks a page: it never carries a command.

private val widgetButtons = mapOf(
    R.id.widget_compose to QuickEntry.COMPOSE,
    R.id.widget_timer to QuickEntry.TIMER,
    R.id.widget_place to QuickEntry.PLACE,
    R.id.widget_catalog to QuickEntry.CATALOG
)

/** Android tells pending intents apart by number. The Quick Settings tile has 0, so these start at 1. */
internal fun widgetIntent(context: Context, entry: QuickEntry): PendingIntent = PendingIntent.getActivity(
    context, 1 + entry.ordinal, quickComposeIntent(context).setAction(entry.action), PendingIntent.FLAG_IMMUTABLE)

internal fun commandWidgetViews(context: Context): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.home_widget)
    for ((button, page) in widgetButtons) views.setOnClickPendingIntent(button, widgetIntent(context, page))
    return views
}

class CommandWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, widgets: IntArray) =
        manager.updateAppWidget(widgets, commandWidgetViews(context))
}
