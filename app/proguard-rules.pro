# Keep osmdroid reflection & tile-source classes intact in release builds
-keep class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**

# Keep Kotlin coroutines & serialization metadata
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**
