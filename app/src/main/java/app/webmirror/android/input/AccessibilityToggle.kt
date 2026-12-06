package app.webmirror.android.input

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * Lists the remote-control accessibility service as enabled only while mirroring, so banking apps do not see a
 * gesture-capable service when WebMirror is idle. Needs WRITE_SECURE_SETTINGS, granted once with adb.
 * Without the grant nothing here does anything and the service simply stays enabled.
 */
object AccessibilityToggle {
    const val GRANT_COMMAND = "adb shell pm grant app.webmirror.android android.permission.WRITE_SECURE_SETTINGS"

    fun hasGrant(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun flat(context: Context): String =
        ComponentName(context, RemoteInputService::class.java).flattenToString()

    /** Adds our service to the enabled list and turns accessibility on. False without the grant. */
    fun enable(context: Context): Boolean = try {
        val cr = context.contentResolver
        val list = withService(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), flat(context))
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list) &&
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    } catch (_: SecurityException) {
        false
    }

    /** Removes only our service. Accessibility stays on while other services remain, and is set to 0 when the list is empty. */
    fun disable(context: Context): Boolean = try {
        val cr = context.contentResolver
        val list = withoutService(Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), flat(context))
        var ok = Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list)
        if (list.isEmpty()) ok = Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) && ok
        ok
    } catch (_: SecurityException) {
        false
    }

    /** "pkg/.Cls" and "pkg/pkg.Cls" both become "pkg/pkg.Cls"; null for text that is not a component. */
    internal fun normalize(entry: String): String? {
        val slash = entry.indexOf('/')
        if (slash <= 0 || slash == entry.length - 1) return null
        val pkg = entry.substring(0, slash)
        var cls = entry.substring(slash + 1)
        if (cls.startsWith(".")) cls = pkg + cls
        return "$pkg/$cls"
    }

    private fun entries(list: String?): List<String> =
        if (list.isNullOrEmpty() || list == "null") emptyList() else list.split(':').filter { it.isNotEmpty() }

    /** The list with [flat] added once (other entries and their order are kept). */
    fun withService(list: String?, flat: String): String {
        val items = entries(list)
        val me = normalize(flat)
        if (items.any { normalize(it) == me }) return items.joinToString(":")
        return (items + flat).joinToString(":")
    }

    /** The list without [flat]; every other entry is kept as it was. */
    fun withoutService(list: String?, flat: String): String {
        val me = normalize(flat)
        return entries(list).filter { normalize(it) != me }.joinToString(":")
    }
}
