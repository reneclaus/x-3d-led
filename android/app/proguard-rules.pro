# Keep core data models and kotlinx.serialization metadata
-keepattributes *Annotation*,InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.x3dled.core.model.** { *; }
-keep,includedescriptorclasses class com.x3dled.core.anim.** { *; }
-keep,includedescriptorclasses class com.x3dled.app.data.** { *; }

# Keep Google ARCore JNI/native bindings
-keep class com.google.ar.core.** { *; }
-dontwarn com.google.ar.core.**

# Keep OkHttp / Conscrypt optional platform reflection warnings quiet
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
