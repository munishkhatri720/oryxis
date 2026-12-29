# JNA and the generated bindings find each other by name.
-keep class com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-dontwarn java.awt.**
# The engine calls these by name.
-keep class org.rustls.platformverifier.** { *; }
-keep class dev.oryxisandroid.Tls { *; }
