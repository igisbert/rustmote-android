# The WebView bridge is called by name from JavaScript.
-keepclassmembers class com.rustmote.android.MainActivity$RustmoteNative {
    @android.webkit.JavascriptInterface <methods>;
}
