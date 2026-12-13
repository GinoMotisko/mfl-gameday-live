package com.mflgameday.live.review

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity

object FlavorReviewLauncherFactory {
  fun create(context: Context): FlavorReviewLauncher = PlayStoreReviewLauncher()
}

/**
 * Per Google Play's official In-App Review Quota guidance
 * (https://developer.android.com/guide/playcore/in-app-review#quotas), explicit call-to-action
 * buttons ("Rate App" in the banner and "Rate on Google Play" in Settings) MUST redirect directly
 * to the Play Store listing rather than invoking `ReviewManager.launchReviewFlow`, which silently
 * no-ops when Play's opaque quota is exhausted.
 */
private class PlayStoreReviewLauncher : FlavorReviewLauncher {

  override fun launchRateApp(activity: ComponentActivity, fromSettings: Boolean): Boolean {
    return openPlayStoreListing(activity)
  }

  private fun openPlayStoreListing(activity: ComponentActivity): Boolean {
    val pkg = activity.packageName
    val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
      addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }
    return runCatching {
      activity.startActivity(marketIntent)
      true
    }.getOrElse {
      runCatching {
        activity.startActivity(
          Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg"))
        )
        true
      }.getOrDefault(false)
    }
  }
}
