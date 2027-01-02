# Only for -Pvisionbridge.shrunk: what the device tests themselves call in libraries they share with the app.
-dontobfuscate
-dontwarn **
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class androidx.test.** { *; }
-keep class org.junit.** { *; }
