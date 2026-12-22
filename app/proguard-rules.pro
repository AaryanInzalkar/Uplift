# Uplift R8 / ProGuard rules
# Add keep rules carefully for Kotlinx Serialization DTOs, Room, and Supabase SDK in Stage 3+.
# Never disable obfuscation globally for release builds.

-keepattributes *Annotation*
-keepattributes SourceFile,LineNumberTable
