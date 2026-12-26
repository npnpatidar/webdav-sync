# Keep kotlinx.serialization generated serializers (Store JSON models).
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod
-dontnote kotlinx.serialization.**
-keepclassmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.webdavsync.data.** {
    *** Companion;
    *** serializer;
}
-keep,includedescriptorclasses class com.webdavsync.data.**$$serializer { *; }
