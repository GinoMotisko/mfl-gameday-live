package com.mflgameday.live.review

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import com.google.android.play.core.review.ReviewManagerFactory

object FlavorReviewLauncherFactory {
  fun create(context: Context): FlavorReviewLauncher = PlayStoreReviewLauncher(context.applicationContext)
}

private class PlayStoreReviewLauncher(
  private val appContext: Context
) : FlavorReviewLauncher {

  override fun launchRateApp(activity: ComponentActivity, fromSettings: Boolean) {
    if (fromSettings) {
      // Explicit user tap inside Settings -> Help & Sync always opens the store listing directly
      // so Google Play's background In-App Review quota never swallows a manual button press.
      openPlayStoreListing(activity)
      return
    }
    runCatching {
      val manager = ReviewManagerFactory.create(appContext)
      manager.requestReviewFlow()
        .addOnSuccessListener { reviewInfo ->
          if (!activity.isFinishing && !activity.isDestroyed) {
            manager.launchReviewFlow(activity, reviewInfo)
          }
        }
        .addOnFailureListener {
          openPlayStoreListing(activity)
        }
    }.onFailure {
      openPlayStoreListing(activity)
    }
  }

  private fun openPlayStoreListing(activity: ComponentActivity) {
    val pkg = activity.packageName
    val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
      addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }
    runCatching {
      activity.startActivity(marketIntent)
    }.onFailure {
      runCatching {
        activity.startActivity(
          Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg"))
        )
      }
    }
  }
}
