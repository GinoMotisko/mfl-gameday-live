package com.mflgameday.live.review

import com.mflgameday.live.diagnostics.TelemetrySnapshot
import com.mflgameday.live.model.GameDaySettings
import com.mflgameday.live.model.OperatingMode

/**
 * Pure, deterministic, 100% Google Play-compliant In-App Review & Feedback trigger policy.
 *
 * Google Play Policy Compliance ("User Ratings, Reviews, and Installs"):
 * - NEVER pre-screens or gates store reviews behind a sentiment filter ("Do you like the app?").
 * - Instead, waits until the user has experienced multiple healthy, crash-free sessions with
 *   real spoken calls, and surfaces a non-intrusive, dismissible banner offering BOTH
 *   `Rate App` and `Send Feedback` unconditionally side-by-side.
 * - Never interrupts active TTS speech, live celebration banners, or pending app-update banners.
 */
object InAppReviewPolicy {
  const val MIN_HEALTHY_SESSIONS = 3L
  const val MIN_SPOKEN_CALLS = 5L
  const val MIN_POLL_SUCCESS_PCT = 90
  const val MAX_DISMISSALS = 2
  const val SNOOZE_DURATION_MILLIS = 45L * 24L * 60L * 60L * 1000L // 45 days

  fun shouldSurfaceReviewAndFeedbackBanner(
    settings: GameDaySettings,
    telemetry: TelemetrySnapshot,
    isNetworkAvailable: Boolean,
    warningMessage: String?,
    isSpeakingNow: Boolean,
    hasActiveCelebrationBanner: Boolean,
    hasActiveUpdateBanner: Boolean,
    hasCompletedReviewOrFeedback: Boolean,
    dismissCount: Int,
    lastDismissedAtMillis: Long,
    dismissedThisProcess: Boolean,
    nowMillis: Long
  ): Boolean {
    if (hasCompletedReviewOrFeedback || dismissedThisProcess) return false
    if (dismissCount >= MAX_DISMISSALS) return false
    if (lastDismissedAtMillis > 0L && (nowMillis - lastDismissedAtMillis) < SNOOZE_DURATION_MILLIS) {
      return false
    }
    if (
      settings.operatingMode == OperatingMode.UNCONFIGURED ||
      settings.operatingMode == OperatingMode.DEMO_SIMULATOR ||
      !settings.hasCompletedQuickTour
    ) {
      return false
    }
    if (!isNetworkAvailable || !warningMessage.isNullOrBlank()) return false
    if (isSpeakingNow || hasActiveCelebrationBanner || hasActiveUpdateBanner) return false
    if (telemetry.crashCount > 0L) return false
    if (telemetry.pollSuccessRatePct < MIN_POLL_SUCCESS_PCT) return false
    return telemetry.sessionsStarted >= MIN_HEALTHY_SESSIONS &&
      telemetry.ttsAnnouncementsSpoken >= MIN_SPOKEN_CALLS
  }
}
