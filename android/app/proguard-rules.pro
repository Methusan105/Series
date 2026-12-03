# libVLC reaches its own classes by name from native code. R8 has no way to see
# that, so a minified release renames org.videolan.libvlc.interfaces.IMedia$Track
# out from under the JNI, FindClass fails, JNI_OnLoad returns JNI_ERR, and
# System.loadLibrary throws — which is an app with no player at all. Keep the
# whole library: the picture is the only reason this app exists.
-keep class org.videolan.libvlc.** { *; }
-keep class org.videolan.libvlc.interfaces.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-dontwarn org.videolan.**

# Methods the WebView calls through the bridge are also reached by name, from
# JavaScript rather than from Kotlin, so they need the same protection.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
