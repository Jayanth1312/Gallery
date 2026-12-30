# JNI, manifest entry points and the separately compiled device checks use
# host names and signatures. Shrink and obfuscate the bundled libraries.
-keep class dev.bloodnative.tour.** { *; }
-keepattributes InnerClasses,EnclosingMethod,Signature,*Annotation*
# Kotlin signatures reference these compile-time nullability annotations.
-dontwarn org.jetbrains.annotations.NotNull
-dontwarn org.jetbrains.annotations.Nullable
