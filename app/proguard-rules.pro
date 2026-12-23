# Uplift ProGuard / R8 keep rules

# Kotlinx Serialization DTOs & Supabase Auth UserSession
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.uplift.app.data.remote.dto.**$$serializer { *; }
-keepclassmembers class com.uplift.app.data.remote.dto.** {
    *** Companion;
}

# Ktor OkHttp / SLF4J optional bindings
-dontwarn org.slf4j.**
-dontwarn io.ktor.**

# Google Tink (Android Keystore)
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
