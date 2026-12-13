# Los metodos JNI se resuelven por nombre: no ofuscar ni eliminar.
-keep class com.btcminer.pixel.nativebridge.NativeMiner { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class **$$serializer { *; }
