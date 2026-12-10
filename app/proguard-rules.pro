# SSHJ / BouncyCastle / EdDSA crypto providers
-keep class net.schmizz.sshj.** { *; }
-keep class net.schmizz.keepalive.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn net.schmizz.sshj.**
-dontwarn net.schmizz.keepalive.**
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**

# kotlinx.serialization DTOs
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.anywhere.app.data.**$$serializer { *; }
-keepclassmembers class dev.anywhere.app.data.** {
    *** Companion;
}
-keepclasseswithmembers class dev.anywhere.app.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
