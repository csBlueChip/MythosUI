# The page calls these through the JS bridge by name: keep them.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
# usb-serial-for-android drivers are found by class.
-keep class com.hoho.android.usbserial.driver.** { *; }
