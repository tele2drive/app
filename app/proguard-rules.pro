# TDLib is called over JNI and by reflection on its generated classes.
-keep class org.drinkless.tdlib.** { *; }
# Rust core entry points.
-keep class com.tele2drive.app.core.NativeCore { *; }
# Rust looks up FtpBridge by name over JNI (FindClass) and calls its static methods; R8 must not strip or rename it.
-keep class com.tele2drive.app.core.FtpBridge { *; }
# NanoHTTPD is reflected on by the WebDAV server.
-keep class fi.iki.elonen.** { *; }
