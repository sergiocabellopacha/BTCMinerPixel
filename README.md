# BTC Miner Pixel

App Android experimental de minado de BTC (Stratum v1, motor nativo SHA-256d). Ver `plan-app-minado-btc-android.md`.

## Compilar

El proyecto no incluye el Gradle Wrapper. Opciones:

1. Abrir la carpeta en Android Studio (Ladybug o superior): sincroniza y genera el wrapper al aceptar el diálogo; o
2. Con Gradle 8.11.1+ instalado, ejecutar una vez `gradle wrapper --gradle-version 8.11.1` en la raíz.

Requisitos: JDK 17, Android SDK (plataforma 36) y, desde SDK Manager, NDK y CMake 3.22.1+.

```
./gradlew assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease    # el hashrate solo es representativo en release
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Firma de release (opcional): definir en `~/.gradle/gradle.properties` las claves `MINER_KEYSTORE`, `MINER_KEYSTORE_PASSWORD`, `MINER_KEY_ALIAS` y `MINER_KEY_PASSWORD`. Si faltan, el APK release queda sin firmar.

## Prueba del núcleo SHA-256 en el PC

```
gcc -O2 -o app/src/main/cpp/test/host_test app/src/main/cpp/test/host_test.c app/src/main/cpp/sha256_portable.c
app/src/main/cpp/test/host_test
```
