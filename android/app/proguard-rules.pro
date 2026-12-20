# Keep core data models and kotlinx.serialization metadata
-keepattributes *Annotation*,InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.reneclaus.x3dled.core.model.** { *; }
-keep,includedescriptorclasses class com.reneclaus.x3dled.core.anim.** { *; }
-keep,includedescriptorclasses class com.reneclaus.x3dled.app.data.** { *; }

# Keep OkHttp / Conscrypt optional platform reflection warnings quiet
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
