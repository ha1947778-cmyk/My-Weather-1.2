# Keep WebView JavaScriptInterface bridge methods intact if minification is enabled
-keepattributes JavascriptInterface
-keepclassmembers class com.example.AndroidWidgetBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes SourceFile,LineNumberTable
