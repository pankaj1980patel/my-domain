package com.mydomain.android

/**
 * Which build this is (productFlavors in app/build.gradle.kts).
 *
 * The "sideload" APK (GitHub Releases) declares neither notification access
 * ([NotifListener]) nor the Accessibility phone helper ([PhoneHelper]):
 * Google Play Protect blocks any app installed from a browser, chat app or
 * file manager that asks for either. Their classes are still here, but
 * Android never starts them, so the UI must not offer to turn them on.
 */
object Flavor {
    /** Notification access and the phone helper are in this build. */
    const val sensitiveServices: Boolean = BuildConfig.SENSITIVE_SERVICES
}
