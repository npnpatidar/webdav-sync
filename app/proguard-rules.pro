# Keep kotlinx.serialization generated serializers (Store JSON models).
-keepattributes Signature
-dontnote kotlinx.serialization.**
-keepclassmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.webdavsync.data.** {
    *** Companion;
    *** serializer;
}
