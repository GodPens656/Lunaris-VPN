-keep class dev.sever.vpn.** { *; }
-keep class io.nekohasekai.** { *; }
-keep class go.** { *; }
-keep class com.chaquo.** { *; }

# JNI looks up these Kotlin methods on concrete callback instances, including anonymous hosts.
-keep class com.follow.clash.core.mobile.Mobile { *; }
-keep interface com.follow.clash.core.FrameReceiver { *; }
-keep interface com.follow.clash.core.PlatformHost { *; }
-keepclassmembers class * implements com.follow.clash.core.FrameReceiver { public boolean onFrame(byte[]); public void onClosed(); }
-keepclassmembers class * implements com.follow.clash.core.PlatformHost { public boolean protect(int); public int resolveUid(int, java.lang.String, java.lang.String); public java.lang.String resolvePackage(int); }
