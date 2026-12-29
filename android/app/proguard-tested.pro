# Only for a release under test (`-Poryxis.testBuildType=release`): the tests
# share these libraries with the app, which must then keep what they call.
# Nothing of the app or the engine belongs here, or the test proves nothing.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.tracing.** { *; }
