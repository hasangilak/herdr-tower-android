package dev.herdertower.phone.api

import android.content.Context

/**
 * Which build of the app this is, told to the tower with every call: [name] is
 * the version as the user sees it ("0.191"), to show; [build] grows with every
 * build, to compare.
 */
data class AppVersion(val name: String, val build: Long) {
    /** Both headers or neither: the tower must never have to guess one from the other. */
    val headers: Map<String, String>
        get() = if (build <= 0 || name.isBlank() || name.any { it !in '!'..'~' }) emptyMap() else mapOf("App-Version" to name, "App-Build" to build.toString())

    companion object {
        /** As installed on this phone, or null when the phone doesn't say: then no call fails for it. */
        fun of(context: Context): AppVersion? = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).let { AppVersion(it.versionName.orEmpty(), it.longVersionCode) }
        }.getOrNull()
    }
}
