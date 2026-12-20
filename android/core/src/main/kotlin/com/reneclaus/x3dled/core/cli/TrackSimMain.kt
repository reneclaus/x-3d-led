package com.reneclaus.x3dled.core.cli

import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.phonetrack.FlashSim
import java.io.File

/**
 * Runs the tracking simulator ([FlashSim]) on a tree map: the phone tracker under the flashlight
 * or under other animations' content (--content).
 *
 * `./gradlew :core:runTrackSim --args="<tree.json> [--scenario mixed|wave|walk|close|fast|all] [--seconds S] [--seeds N] [--fps F] [--no-color] [--search-delay ms|measured] [--tilt deg] [--map-err m] [--latency ms] [--ambient glow 0..1] [--beam angle°] [--content flashlight|slice|gif|target|seek]"`
 */
object TrackSimMain {
    @JvmStatic
    fun main(args: Array<String>) {
        var tree: File? = null
        var scenarios = listOf("mixed")
        var cfg = FlashSim.Config()
        var seeds = 1
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--scenario" -> scenarios = args[++i].let { if (it == "all") listOf("mixed", "wave", "walk", "close", "fast") else it.split(",") }
                "--seconds" -> cfg = cfg.copy(seconds = args[++i].toDouble())
                "--fps" -> cfg = cfg.copy(fps = args[++i].toInt())
                "--seeds" -> seeds = args[++i].toInt()
                "--no-color" -> cfg = cfg.copy(useColor = false)
                "--search-delay" -> cfg = cfg.copy(searchDelayMs = args[++i].let { if (it == "measured") null else it.toDouble() })
                "--tilt" -> cfg = cfg.copy(tiltErrDeg = args[++i].toDouble())
                "--map-err" -> cfg = cfg.copy(mapErrM = args[++i].toDouble())
                "--latency" -> cfg = cfg.copy(latencyMs = args[++i].toDouble())
                "--ambient" -> cfg = cfg.copy(ambient = args[++i].toFloat())
                "--beam" -> cfg = cfg.copy(coneDeg = args[++i].toFloat())
                "--no-rolling" -> cfg = cfg.copy(rollingGeometry = false)
                "--skew" -> cfg = cfg.copy(rollingSkewMs = args[++i].toDouble())
                "--content" -> cfg = cfg.copy(content = args[++i])
                else -> tree = File(args[i])
            }
            i++
        }
        val cloud = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), (tree ?: error("usage: <tree.json> [options]")).readText())
        for (sc in scenarios) {
            for (seed in 1..seeds) {
                val c = cfg.copy(scenario = sc, seed = seed)
                println(FlashSim(cloud, c).run())
            }
        }
    }
}
