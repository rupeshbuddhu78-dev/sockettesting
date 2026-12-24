# ============================================================
# Release protection + feature-safe keeps
# Obfuscate app logic; keep Android / network / WebRTC entry points
# ============================================================

-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'
-flattenpackagehierarchy 'o'
-overloadaggressively

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault,*Annotation*
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Strip Log calls in release
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
    public static *** w(...);
    public static *** e(...);
    public static *** wtf(...);
}

# ---- Android components (must keep names from Manifest) ----
-keep public class * extends android.app.Application { public <init>(); }
-keep public class * extends android.app.Activity { public <init>(); }
-keep public class * extends android.app.Service { public <init>(); }
-keep public class * extends android.content.BroadcastReceiver { public <init>(); }
-keep public class * extends android.content.ContentProvider { public <init>(); }
-keep public class * extends android.accessibilityservice.AccessibilityService { public <init>(); }
-keep public class * extends android.service.notification.NotificationListenerService { public <init>(); }
-keep public class * extends android.app.admin.DeviceAdminReceiver { public <init>(); }
-keep public class * extends androidx.lifecycle.LifecycleService { public <init>(); }

-keepclassmembers class * extends android.app.Service {
    public <init>();
}

# ---- Entire app package kept (features stable; still shrinks deps + strips logs) ----
# Names of com.example.childapp stay; third-party code obfuscated/shrunk.
-keep class com.example.childapp.** { *; }
-keepclassmembers class com.example.childapp.** { *; }

# ---- Retrofit / OkHttp / Gson ----
-keep,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-keep class retrofit2.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.gson.** { *; }
-keepclassmembers,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}
-dontwarn retrofit2.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# ---- Socket.IO ----
-keep class io.socket.** { *; }
-keep class org.json.** { *; }
-dontwarn io.socket.**

# ---- WebRTC ----
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# ---- CameraX / Lifecycle ----
-keep class androidx.camera.** { *; }
-keep class androidx.lifecycle.** { *; }
-dontwarn androidx.camera.**

# ---- Parcelable / Serializable ----
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# ---- Native methods ----
-keep class com.example.childapp.NativeServerConfig { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ---- Enums ----
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ---- R classes ----
-keepclassmembers class **.R$* {
    public static <fields>;
}
