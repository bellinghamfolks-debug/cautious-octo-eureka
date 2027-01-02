# Only for -Pvisionbridge.shrunk: what the device tests themselves call in libraries they share with the app.
-dontobfuscate
-dontwarn **
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
# The Compose test library reaches far into the app's copy of Compose; the app itself never does. The candidate as it
# ships, without these, is opened by scripts/open_shrunk_app.py in the same CI job.
-keep class androidx.compose.ui.** { *; }
-keep class androidx.compose.runtime.** { *; }
-keep class androidx.tracing.** { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class androidx.core.os.ConfigurationCompat { *; }
-keep class androidx.core.os.LocaleListCompat { *; }
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
