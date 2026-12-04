package io.github.topiautio.blemeshctl.quick

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.SharedPreferencesLibraryStorage

/**
 * The home-screen widget: Päälle and Pois for a light or group, and optionally one scene. Its
 * status line says what was written and whether it was acknowledged, never the light's state.
 */
class QuickWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, views(context, it)) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        val store = QuickActionService.quickStore(context)
        ids.forEach(store::removeWidget)
    }

    companion object {
        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, QuickWidgetProvider::class.java))
            ids.forEach { manager.updateAppWidget(it, views(context, it)) }
        }

        fun views(context: Context, id: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_quick)
            val config = QuickActionService.quickStore(context).widget(id)
            if (config == null) {
                views.setTextViewText(R.id.widgetTitle, context.getString(R.string.quick_widget_unconfigured))
                views.setTextViewText(R.id.widgetStatus, context.getString(R.string.quick_widget_configure_hint))
                views.setViewVisibility(R.id.widgetButtons, View.GONE)
                views.setOnClickPendingIntent(R.id.widgetRoot, configureIntent(context, id))
                return views
            }
            val source = QuickStore.widgetSource(id)
            val texts = QuickActionService.quickTexts(context)
            val record = QuickActionService.quickStore(context).result(source)
            views.setTextViewText(R.id.widgetTitle, targetName(context, config.target))
            views.setTextViewText(
                R.id.widgetStatus,
                texts.widgetStatus(record, QuickRuns.isRunning(source), config.scene),
            )
            views.setViewVisibility(R.id.widgetButtons, View.VISIBLE)
            views.setOnClickPendingIntent(R.id.widgetOn, actionIntent(context, source, QuickKind.ON))
            views.setOnClickPendingIntent(R.id.widgetOff, actionIntent(context, source, QuickKind.OFF))
            if (config.scene != null) {
                views.setViewVisibility(R.id.widgetScene, View.VISIBLE)
                views.setTextViewText(R.id.widgetScene, config.scene)
                views.setOnClickPendingIntent(R.id.widgetScene, actionIntent(context, source, QuickKind.SCENE))
            } else {
                views.setViewVisibility(R.id.widgetScene, View.GONE)
            }
            views.setOnClickPendingIntent(R.id.widgetRoot, configureIntent(context, id))
            return views
        }

        private fun targetName(context: Context, target: ControlTarget): String = when (target) {
            is ControlTarget.Light -> LightLibrary(SharedPreferencesLibraryStorage(context)).displayName(target.address)
            is ControlTarget.Group -> context.getString(R.string.timer_target_group, target.name)
        }

        private fun actionIntent(context: Context, source: String, kind: QuickKind): PendingIntent =
            PendingIntent.getForegroundService(
                context,
                0,
                QuickActionService.intent(context, source, kind),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        private fun configureIntent(context: Context, id: Int): PendingIntent = PendingIntent.getActivity(
            context,
            id,
            Intent(context, WidgetConfigActivity::class.java)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .setData(android.net.Uri.parse("blemeshctl-widget://$id")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
