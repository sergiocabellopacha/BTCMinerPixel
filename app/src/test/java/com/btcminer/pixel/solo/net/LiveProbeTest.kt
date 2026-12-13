package com.btcminer.pixel.solo.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Read-only check against the live mainnet. Runs only with env SOLO_LIVE=1. */
class LiveProbeTest {
    @Test
    fun liveTip() = runBlocking {
        assumeTrue(System.getenv("SOLO_LIVE") == "1")
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val net = SoloNetwork(scope, { println("LIVE> $it") })
        net.start()
        try {
            val t = withTimeout(120_000) { net.tip.filterNotNull().first() }
            println("LIVE TIP $t")
            println("LIVE STATUS ${net.status.value}")
        } finally {
            net.stop()
            scope.cancel()
        }
    }
}
