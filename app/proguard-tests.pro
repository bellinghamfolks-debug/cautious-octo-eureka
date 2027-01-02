# Only for -Pvisionbridge.shrunk: what the device tests themselves call in libraries they share with the app.
-dontobfuscate
-dontwarn **
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
# The Compose test library reaches these in the app's copy of Compose; the app itself never does.
-keep class androidx.compose.ui.platform.InfiniteAnimationPolicy { *; }
-keep class androidx.compose.ui.platform.InfiniteAnimationPolicy$DefaultImpls { *; }
-keep class androidx.compose.ui.platform.PlatformTextInputInterceptor { *; }
-keep class androidx.compose.ui.semantics.** { *; }
-keep class androidx.compose.ui.unit.** { *; }
-keep class androidx.compose.ui.window.DialogWindowProvider { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class androidx.core.os.ConfigurationCompat { *; }
-keep class androidx.core.os.LocaleListCompat { *; }
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
