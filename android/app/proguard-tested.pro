# Only for a release under test (`-Poryxis.testBuildType=release`): the tests
# share these libraries with the app, which must then keep what they call.
# Nothing that is found by name belongs here, or the test proves nothing.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.tracing.** { *; }
# Called by its test, and by the app only through what R8 made of it.
-keep class dev.oryxisandroid.ScreenLock** { *; }
