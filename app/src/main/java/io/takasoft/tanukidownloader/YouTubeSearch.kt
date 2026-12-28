package io.takasoft.tanukidownloader

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.graphics.drawable.toBitmap
import java.net.URLEncoder

internal object YouTubeSearch {
    const val ACTION_USE_LINK = "io.takasoft.tanukidownloader.action.USE_BROWSER_LINK"

    fun resultsUrl(query: String): String? = query.trim().takeIf { it.isNotEmpty() }?.let {
        "https://www.youtube.com/results?search_query=${URLEncoder.encode(it, Charsets.UTF_8.name())}"
    }

    /**
     * Opens YouTube results for [query]. The YouTube app is used when it handles the link.
     * Otherwise a browser tab opens with a "Use this link" button that fills in the link box.
     */
    fun launch(activity: MainActivity, query: String) {
        val url = resultsUrl(query) ?: return
        val uri = Uri.parse(url)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER))
                return
            } catch (_: ActivityNotFoundException) {
                // No app other than a browser handles YouTube links. Use the browser tab below.
            }
        }
        val genericWeb = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com"))
        val browsers = activity.packageManager.queryIntentActivities(genericWeb, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }
        val browser = CustomTabsClient.getPackageName(activity, browsers)
        if (browser == null) {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            return
        }

        // The browser supplies its current page as intent data. The link follows the "Use this link"
        // preview setting. A video picked in the YouTube app above comes back as an ordinary share.
        val callback = PendingIntent.getActivity(
            activity, 0, Intent(activity, MainActivity::class.java).setAction(ACTION_USE_LINK),
            PendingIntent.FLAG_MUTABLE,
        )
        val icon = checkNotNull(activity.getDrawable(R.drawable.ic_import_link)).toBitmap()
        val tab = CustomTabsIntent.Builder()
            .setShareState(CustomTabsIntent.SHARE_STATE_ON)
            .setActionButton(icon, activity.getString(R.string.use_this_link), callback, true)
            .build().apply { intent.setPackage(browser) }
        tab.launchUrl(activity, uri)
    }
}
