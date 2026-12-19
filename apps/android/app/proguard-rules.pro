# Keep the JNI bridge: method names must survive shrinking so the native
# library can resolve them.
-keep class com.mydomain.android.RustNet { *; }

# UniFFI's generated Kotlin (package set in rust/uniffi.toml) talks to the
# Rust core through JNA, which reads these interfaces, structures and
# callbacks by reflection: keep them whole.
-keep class com.mydomain.android.ffi.** { *; }

# JNA itself: native library loading, Structure fields, Callback methods.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# Shizuku: Privileged.kt calls its hidden newProcess by reflection.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.**
-dontwarn moe.shizuku.**
