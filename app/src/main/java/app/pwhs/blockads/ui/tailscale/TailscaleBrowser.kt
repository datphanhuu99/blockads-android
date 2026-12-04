package app.pwhs.blockads.ui.tailscale

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

internal fun openTailscaleBrowser(context: Context, url: String): String? {
    val uri = Uri.parse(url)
    try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
        return null
    } catch (_: Exception) {
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            null
        } catch (_: ActivityNotFoundException) {
            "No browser available to open Tailscale sign in"
        } catch (_: SecurityException) {
            "Unable to open Tailscale sign in"
        }
    }
}
