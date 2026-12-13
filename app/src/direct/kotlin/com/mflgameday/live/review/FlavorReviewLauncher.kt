package com.mflgameday.live.review

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity

object FlavorReviewLauncherFactory {
  fun create(context: Context): FlavorReviewLauncher = DirectEditionReviewLauncher()
}

/**
 * Direct Pro APK (`com.mflgameday.live`) review launcher — zero Play Core bytes compiled into Direct APK.
 * Direct users who tap Rate are routed cleanly to the public Google Play listing (or motisko.com/gameday fallback).
 */
private class DirectEditionReviewLauncher : FlavorReviewLauncher {
  override fun launchRateApp(activity: ComponentActivity, fromSettings: Boolean): Boolean {
    return runCatching {
      activity.startActivity(
        Intent(
          Intent.ACTION_VIEW,
          Uri.parse("https://play.google.com/store/apps/details?id=com.motiskoventures.gameday")
        )
      )
      true
    }.getOrElse {
      runCatching {
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.motisko.com/gameday")))
        true
      }.getOrDefault(false)
    }
  }
}
