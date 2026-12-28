# TDLib is called over JNI and by reflection on its generated classes.
-keep class org.drinkless.tdlib.** { *; }
# Rust core entry points.
-keep class com.tele2drive.app.core.NativeCore { *; }
# NanoHTTPD is reflected on by the WebDAV server.
-keep class fi.iki.elonen.** { *; }
