# BTC Miner Pixel

Aplicación Android experimental para minar Bitcoin desde dispositivos Pixel y otros dispositivos Android ARM64. Incluye minería a través de pools Stratum V1 y un modo de minería en solitario.

> **Aviso:** un teléfono tiene una capacidad de minado insignificante frente al hardware especializado (ASIC). La probabilidad de encontrar un bloque en modo solo es prácticamente nula y la minería puede consumir batería y generar calor. Usa la aplicación bajo tu responsabilidad y vigila la temperatura del dispositivo.

## Funcionalidades

- Motor nativo SHA-256d para `arm64-v8a`.
- Minería mediante pools compatibles con Stratum V1, con opciones preconfiguradas y configuración personalizada.
- Modo solo experimental: consulta la red Bitcoin por P2P y APIs; la inclusión de transacciones del mempool es opcional.
- Servicio de primer plano para mantener la tarea de minado activa mientras se ejecuta.
- Perfiles de potencia y controles automáticos según temperatura, batería, carga y conexión Wi-Fi.
- Panel de estado, estadísticas, registro y widget.
- Validación de direcciones Bitcoin.

Cuando el pool paga directamente a una wallet, configura únicamente tu **dirección pública**. Nunca introduzcas claves privadas ni frases semilla. En los pools que requieren cuenta, los pagos y la dirección de cobro se gestionan en el sitio web del propio pool.

## Requisitos

- Android 14 (API 34) o posterior.
- Dispositivo con ABI `arm64-v8a`.
- JDK 17.
- Android SDK con la plataforma 36.
- Android NDK y CMake 3.22.1 o posterior.
- Gradle 8.11.1 para compilar desde la línea de comandos.

## Compilar e instalar

Clona el repositorio y entra en su directorio:

```sh
git clone https://github.com/sergiocabellopacha/BTCMinerPixel.git
cd BTCMinerPixel
```

El repositorio no incluye Gradle Wrapper. Con Gradle instalado y disponible en `PATH`, ejecuta:

```sh
gradle testDebugUnitTest
gradle assembleDebug
```

El APK de depuración se genera en `app/build/outputs/apk/debug/app-debug.apk`. Para instalarlo en un dispositivo conectado con `adb`:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

También puedes abrir el proyecto en Android Studio y compilarlo desde el IDE. Para generar un Gradle Wrapper local, ejecuta `gradle wrapper --gradle-version 8.11.1` en la raíz y, a partir de entonces, usa `./gradlew` en Linux/macOS o `gradlew.bat` en Windows.

## Uso básico

1. Abre **Ajustes** y elige **Pool** o **Solo propio**.
2. En modo pool, selecciona un pool preconfigurado o introduce los datos de uno compatible. Configura la dirección Bitcoin o la cuenta del pool, según corresponda.
3. En modo solo, introduce y verifica una dirección Bitcoin de mainnet.
4. Selecciona un perfil de potencia y revisa las reglas de batería y temperatura.
5. Inicia el minado desde el panel. El servicio puede requerir permiso para mostrar notificaciones; Android también puede limitar su ejecución en segundo plano.

Los cambios de modo, dirección y pool se aplican al volver a iniciar el minado. Comprueba cuidadosamente la dirección y las condiciones de pago del pool antes de empezar.

## Firma de una versión release

La firma es opcional para compilar. Para firmar un APK release, define estas propiedades en el archivo personal `~/.gradle/gradle.properties` (no las añadas al repositorio):

```properties
MINER_KEYSTORE=C:/ruta/miner-pixel.jks
MINER_KEYSTORE_PASSWORD=...
MINER_KEY_ALIAS=miner
MINER_KEY_PASSWORD=...
```

Después ejecuta:

```sh
gradle assembleRelease
```

Si no están definidas las cuatro propiedades, el APK release se genera sin firmar.

## Prueba nativa SHA-256

Con GCC instalado, puedes compilar y ejecutar la prueba del núcleo portable:

```sh
gcc -O2 -o app/src/main/cpp/test/host_test app/src/main/cpp/test/host_test.c app/src/main/cpp/sha256_portable.c
app/src/main/cpp/test/host_test
```

## Estado del proyecto

Este proyecto es experimental y se ofrece tal cual. No garantiza compatibilidad con todos los pools, recompensas ni funcionamiento ininterrumpido; las recompensas dependen del pool, la red Bitcoin y sus condiciones.
