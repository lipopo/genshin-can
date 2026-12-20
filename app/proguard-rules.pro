# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.teyvat.companion.**$$serializer { *; }
-keepclassmembers class com.teyvat.companion.** { *** Companion; }
-keepclasseswithmembers class com.teyvat.companion.** { kotlinx.serialization.KSerializer serializer(...); }
