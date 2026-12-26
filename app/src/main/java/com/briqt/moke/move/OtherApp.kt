package com.briqt.moke.move

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.briqt.moke.BuildConfig
import com.briqt.moke.R

/** Whether the app with the other package name is there. One with another signature only took the name, and is not it. */
internal fun Context.otherAppInstalled(): Boolean =
    packageManager.checkSignatures(packageName, BuildConfig.OTHER_PACKAGE) == PackageManager.SIGNATURE_MATCH

/**
 * Whether the system knows nothing of the other app any more, and so none of its data is left. That is not so for one
 * that is only archived or hidden, and not certain if the system does not answer.
 */
internal fun Context.otherAppGone(): Boolean {
    val also = PackageManager.MATCH_UNINSTALLED_PACKAGES
    return try {
        when {
            Build.VERSION.SDK_INT >= 35 -> packageManager.getPackageInfo(BuildConfig.OTHER_PACKAGE,
                PackageManager.PackageInfoFlags.of(also.toLong() or PackageManager.MATCH_ARCHIVED_PACKAGES))
            else -> packageManager.getPackageInfo(BuildConfig.OTHER_PACKAGE, also)
        }
        false
    } catch (_: PackageManager.NameNotFoundException) {
        true
    } catch (_: RuntimeException) {
        false
    }
}

/** Tells the new app that the user comes from the earlier one. It asks before it does anything. */
internal const val EXTRA_MOVE = "com.briqt.moke.extra.MOVE"

/** From an app in sight only. */
internal fun Context.openOtherApp() {
    val start = packageManager.getLaunchIntentForPackage(BuildConfig.OTHER_PACKAGE)?.takeIf { otherAppInstalled() }?.putExtra(EXTRA_MOVE, true)
    if (start == null || runCatching { startActivity(start) }.isFailure) Toast.makeText(this, R.string.link_open_failed, Toast.LENGTH_SHORT).show()
}

/** The system asks the user. */
internal fun Context.uninstall(name: String) {
    runCatching { startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", name, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
