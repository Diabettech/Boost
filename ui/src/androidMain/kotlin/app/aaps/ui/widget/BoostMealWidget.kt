package app.aaps.ui.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.di.injectMetroMembers
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.ui.R
import app.aaps.ui.widget.boost.BoostBobbleBitmapRenderer
import app.aaps.ui.widget.boost.BoostMealWidgetFormat
import app.aaps.ui.widget.boost.BoostMealWidgetState
import app.aaps.ui.widget.boost.BoostMealWidgetStateLoader
import app.aaps.ui.widget.boost.BoostWidgetFormat
import dev.zacsweers.metro.HasMemberInjections
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Boost meal widgets, drawn from the `boost` record rather than the flat `boostV5_*` fields.
 *
 * Layout: the glucose bobble on the left; on the right the meal phase (or why Boost is off), the dose
 * with what limited or raised it, the meal-score bar of the Boost overview, and IOB, DynISF and target.
 * The large widget adds the first part of the Boost reason underneath. Tapping opens the Boost overview.
 *
 * A classic [AppWidgetProvider] with RemoteViews, like [BoostWidget]: `WidgetUpdaterImpl` sends each
 * provider an explicit broadcast so no other widget receives it.
 */
@HasMemberInjections
abstract class BoostMealWidgetBase : AppWidgetProvider() {

    @Inject lateinit var aapsLogger: AAPSLogger
    @Inject lateinit var boostMealWidgetStateLoader: BoostMealWidgetStateLoader
    @Inject lateinit var config: Config

    /** True for the large widget, which shows the reason. */
    protected abstract val withReason: Boolean

    /** Minimum height in the widget info, where the base text sizes fit. */
    protected abstract val baseHeightDp: Int

    override fun onReceive(context: Context, intent: Intent) {
        context.injectMetroMembers(this)
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        // Only this provider's ids, as in BoostWidget, so one widget never draws over another's.
        val myIds = appWidgetManager.getAppWidgetIds(ComponentName(context, javaClass)).toSet()
        updateWidgets(context, appWidgetManager, appWidgetIds.filter { it in myIds })
    }

    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle?) {
        updateWidgets(context, appWidgetManager, listOf(appWidgetId))
    }

    private fun updateWidgets(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: List<Int>) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                for (appWidgetId in appWidgetIds) {
                    val views = RemoteViews(context.packageName, R.layout.boost_meal_widget_layout)
                    views.setOnClickPendingIntent(R.id.boost_meal_widget_layout, BoostWidget.openBoostOverviewIntent(context))

                    val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
                    val widthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                    val heightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, baseHeightDp)
                    applyTextSizes(views, BoostMealWidgetFormat.computeTextSizes(widthDp, heightDp, baseHeightDp))

                    if (config.appInitialized) {
                        val state = boostMealWidgetStateLoader.loadState(appWidgetId)
                        applyState(context, views, state, heightDp)
                    }
                    appWidgetManager.updateAppWidget(appWidgetId, views)
                }
            } catch (t: Throwable) {
                aapsLogger.error(LTag.WIDGET, "${javaClass.simpleName} update failed: ${t.message}", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun applyTextSizes(views: RemoteViews, s: BoostMealWidgetFormat.TextSizes) {
        views.setTextViewTextSize(R.id.meal_phase, TypedValue.COMPLEX_UNIT_SP, s.phase)
        views.setTextViewTextSize(R.id.meal_dose, TypedValue.COMPLEX_UNIT_SP, s.line)
        views.setTextViewTextSize(R.id.meal_reason, TypedValue.COMPLEX_UNIT_SP, s.line)
        views.setTextViewTextSize(R.id.time_ago, TypedValue.COMPLEX_UNIT_SP, s.timeAgo)
        for (id in LABEL_IDS) views.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, s.label)
        for (id in VALUE_IDS) views.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, s.value)
    }

    private fun applyState(context: Context, views: RemoteViews, state: BoostMealWidgetState, heightDp: Int) {
        val base = state.base
        base.backgroundColor?.let { views.setInt(R.id.boost_meal_widget_layout, "setBackgroundColor", it) }

        // The bobble shares the height with the reason on the large widget, so it is sized from the top row.
        val density = context.resources.displayMetrics.density
        val bobbleHeightDp = if (withReason) heightDp * 2 / 3 else heightDp
        val sizePx = (BoostWidgetFormat.bobbleSizeDp(bobbleHeightDp) * density).toInt()
        views.setImageViewBitmap(R.id.bg_bobble, BoostBobbleBitmapRenderer.render(sizePx, density, base.bobble))
        views.setTextViewText(R.id.time_ago, base.timeAgoText)

        views.setTextViewText(R.id.meal_phase, state.phaseText)
        views.setTextColor(R.id.meal_phase, state.phaseColor)
        views.setTextViewText(R.id.meal_dose, state.doseText)
        views.setTextColor(R.id.meal_dose, state.doseColor)

        views.setProgressBar(R.id.meal_score_bar, 100, state.scorePercent, false)
        views.setColorStateList(R.id.meal_score_bar, "setProgressTintList", ColorStateList.valueOf(state.phaseColor))
        views.setTextViewText(R.id.meal_score, state.scoreText)

        views.setTextViewText(R.id.iob, base.iobText)
        views.setTextViewText(R.id.dynisf, base.dynIsfText)
        views.setTextViewText(R.id.temp_target, base.targetText)
        views.setTextColor(R.id.temp_target, base.targetColor)

        val showReason = withReason && state.reasonText.isNotEmpty()
        views.setViewVisibility(R.id.meal_reason, if (showReason) View.VISIBLE else View.GONE)
        if (showReason) views.setTextViewText(R.id.meal_reason, state.reasonText)
    }

    private companion object {

        val LABEL_IDS = intArrayOf(R.id.label_score, R.id.label_iob, R.id.label_dynisf, R.id.label_target)
        val VALUE_IDS = intArrayOf(R.id.meal_score, R.id.iob, R.id.dynisf, R.id.temp_target)
    }
}

/** The 4 x 2 Boost meal widget. */
class BoostMealWidget : BoostMealWidgetBase() {

    override val withReason = false
    override val baseHeightDp = 110
}

/** The 4 x 3 Boost meal widget, with the reason. */
class BoostMealWidgetLarge : BoostMealWidgetBase() {

    override val withReason = true
    override val baseHeightDp = 180
}
