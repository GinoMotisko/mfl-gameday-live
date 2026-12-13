package com.mflgameday.live.review

import android.content.Context
import androidx.activity.ComponentActivity
import com.mflgameday.live.diagnostics.DiagnosticsLogger
import com.mflgameday.live.diagnostics.GameDayFirebaseBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ReviewPromptState(
  val hasCompletedReviewOrFeedback: Boolean = false,
  val dismissCount: Int = 0,
  val lastDismissedAtMillis: Long = 0L,
  val dismissedThisProcess: Boolean = false
)

interface FlavorReviewLauncher {
  fun launchRateApp(activity: ComponentActivity, fromSettings: Boolean): Boolean
}

class ReviewPromptController(context: Context) {
  private val appContext = context.applicationContext
  private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val launcher: FlavorReviewLauncher = FlavorReviewLauncherFactory.create(appContext)

  private val _state = MutableStateFlow(loadPersistedState())
  val state: StateFlow<ReviewPromptState> = _state.asStateFlow()

  private fun loadPersistedState(): ReviewPromptState = ReviewPromptState(
    hasCompletedReviewOrFeedback = prefs.getBoolean(KEY_COMPLETED, false),
    dismissCount = prefs.getInt(KEY_DISMISS_COUNT, 0),
    lastDismissedAtMillis = prefs.getLong(KEY_LAST_DISMISSED_MILLIS, 0L),
    dismissedThisProcess = false
  )

  fun onRateAppTapped(activity: ComponentActivity, fromSettings: Boolean = false) {
    val launched = launcher.launchRateApp(activity, fromSettings = fromSettings)
    if (launched) {
      markCompleted("rate_tapped", fromSettings)
    }
  }

  fun onSendFeedbackTapped(context: Context, fromSettings: Boolean = false) {
    markCompleted("feedback_tapped", fromSettings)
    DiagnosticsLogger.emailFeedbackIntent(context)
  }

  fun onDismissBanner() {
    val now = System.currentTimeMillis()
    val nextCount = (_state.value.dismissCount + 1).coerceAtMost(99)
    prefs.edit()
      .putInt(KEY_DISMISS_COUNT, nextCount)
      .putLong(KEY_LAST_DISMISSED_MILLIS, now)
      .apply()
    _state.value = _state.value.copy(
      dismissCount = nextCount,
      lastDismissedAtMillis = now,
      dismissedThisProcess = true
    )
    GameDayFirebaseBridge.logEvent(
      context = appContext,
      eventName = "review_banner_action",
      params = mapOf("action" to "dismissed", "dismiss_count" to nextCount)
    )
  }

  private fun markCompleted(action: String, fromSettings: Boolean) {
    prefs.edit().putBoolean(KEY_COMPLETED, true).apply()
    _state.value = _state.value.copy(
      hasCompletedReviewOrFeedback = true,
      dismissedThisProcess = true
    )
    GameDayFirebaseBridge.logEvent(
      context = appContext,
      eventName = "review_banner_action",
      params = mapOf("action" to action, "from_settings" to fromSettings)
    )
  }

  companion object {
    private const val PREFS_NAME = "mfl_gameday_review_prefs"
    private const val KEY_COMPLETED = "review_or_feedback_completed"
    private const val KEY_DISMISS_COUNT = "review_banner_dismiss_count"
    private const val KEY_LAST_DISMISSED_MILLIS = "review_banner_last_dismissed_millis"
  }
}
