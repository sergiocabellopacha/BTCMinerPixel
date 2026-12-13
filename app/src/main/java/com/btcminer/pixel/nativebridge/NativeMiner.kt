package com.btcminer.pixel.nativebridge

/**
 * Puente JNI al motor nativo (libminer.so). Nunca se cruza JNI por hash.
 *
 * Convenciones de bytes:
 *  - Las cabeceras (76 bytes = todo menos el nonce) van en el layout final de la cabecera (little-endian).
 *  - SHA-256d produce un numero little-endian: para mostrar/comparar hay que invertir los bytes.
 *  - shareTarget, pollSamples() y bestHash() usan "display order" (big-endian, ceros a la izquierda).
 */
object NativeMiner {
    init {
        System.loadLibrary("miner")
    }

    external fun hasShaExtension(): Boolean

    /** Vector del bloque genesis: SHA-256d y bucle de escaneo (encuentra el nonce 2083236893). */
    external fun selfTest(): Boolean

    /** H/s de un solo hilo. Bloquea `seconds` segundos: llamar fuera del hilo principal. */
    external fun benchmark(seconds: Int): Double

    /** Crea los hilos (inactivos hasta recibir un job). mask 0 = sin afinidad. Reinicia contadores y colas. */
    external fun start(threads: Int, cpuMask: Long)

    external fun stop()

    /** headers = threads*76 bytes (uno por hilo); shareTarget = 32 bytes big-endian. */
    external fun setJob(generation: Long, headers: ByteArray, shareTarget: ByteArray)

    /** Nuevo header (p. ej. otro extranonce2) para un hilo tras agotar el espacio de nonces. */
    external fun setThreadHeader(thread: Int, generation: Long, header76: ByteArray)

    external fun setPower(activeThreads: Int, dutyPercent: Int)

    /** Hashes acumulados desde start(). */
    external fun totalHashes(): Long

    /** Bit i activo cuando el hilo i agoto 2^32 nonces de su header y espera uno nuevo. */
    external fun exhaustedMask(): Long

    /** Triples planos [thread, generation, nonce (32 bits sin signo en un Long)]; vacia la cola. */
    external fun pollShares(): LongArray

    /** Hashes de 32 bytes concatenados (display order); vacia el anillo. */
    external fun pollSamples(): ByteArray

    /** Mejor hash hasta ahora (32 bytes, display order); todo 0xFF si no hay ninguno. */
    external fun bestHash(): ByteArray
}
