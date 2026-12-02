-keepattributes JavascriptInterface
-keep class com.nick.applepodcasts.webview.PodcastJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
