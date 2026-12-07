package app.webmirror.android.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Android 17 (SDK 37) apps that target 37 need the local network permission to exchange traffic with devices on the
 * hotspot; without it the system silently drops the server's replies. Older Android versions do not have it.
 */
object LocalNetworkAccess {
    const val PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK
    private const val FIRST_SDK = 37

    /** Whether the permission has to be granted on this Android version. */
    fun needed(): Boolean = needed(Build.VERSION.SDK_INT)

    fun needed(sdkInt: Int): Boolean = sdkInt >= FIRST_SDK

    /** True when it is needed on this Android version and not granted. */
    fun isMissing(context: Context): Boolean =
        isMissing(Build.VERSION.SDK_INT, context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED)

    fun isMissing(sdkInt: Int, granted: Boolean): Boolean = needed(sdkInt) && !granted
}
