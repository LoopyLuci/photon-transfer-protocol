# ---- PHOTONP JNI bridge ----
-keep class com.photonp.ot.ml.** { *; }
-keepclasseswithmembernames class com.photonp.ot.ml.** {
    native <methods>;
}

# Annotation used to mark classes/members referenced from Rust via JNI
-keep @com.photonp.ot.ml.KeepForJni class * { *; }
-keep @com.photonp.ot.ml.KeepForJni interface * { *; }

# Rust loads these reflective call sites by name
-keepclassmembers class com.photonp.ot.codec.** {
    <init>(...);
    *;
}

# ---- Kotlin serialization ----
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.photonp.ot.**$$serializer { *; }
-keepclassmembers class com.photonp.ot.** {
    *** Companion;
}
-keepclasseswithmembers class com.photonp.ot.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- Hilt / Dagger ----
-keep,allowobfuscation,allowshrinking interface dagger.hilt.internal.GeneratedComponent
-keep class dagger.hilt.** { *; }

# ---- CameraX ----
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# ---- Okio ----
-dontwarn okio.**

# ---- Enums used by serialization in transfer sessions ----
-keepclassmembers enum com.photonp.ot.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
