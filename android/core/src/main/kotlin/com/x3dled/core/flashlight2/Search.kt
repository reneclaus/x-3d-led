package com.x3dled.core.flashlight2

import com.x3dled.core.flashlight.CamPose
import com.x3dled.core.flashlight.CameraModel
import com.x3dled.core.flashlight.PassiveTracker
import com.x3dled.core.flashlight.PoseScorer
import com.x3dled.core.flashlight.Spots
import com.x3dled.core.model.LedCloud

/** A finished search: the frame it ran on and the pose it found there (null: none). */
class SearchResult(val frame: SpotFrame, val pose: CamPose?, val ms: Double, val reason: String)

/** Runs searches for a lost [IdentityTracker], one at a time, possibly on another thread. */
interface SearchRunner {
    /** A search is running or its result has not been collected. */
    val busy: Boolean

    /**
     * Starts a search on [frame] ([levels]: each LED's brightest channel while it was taken;
     * [order]: the spots in the order to use them, best voters first). False when busy.
     */
    fun submit(frame: SpotFrame, levels: IntArray?, order: IntArray): Boolean

    /** The finished search's result once it is due at [nowNs] (System.nanoTime), else null. */
    fun poll(nowNs: Long): SearchResult?

    fun close() = Unit
}

/**
 * The search itself: Flashlight's [PassiveTracker] (Hough seeds, polishing on the [PoseScorer],
 * refinement, its acceptance tests and second-agreeing-fix rule) on Flashlight2's spots. Those
 * are undistorted, so it sees them through an ideal pinhole camera with the same focal length.
 * Not thread-safe: use it on one thread (the GPU scorer's). [scorer] is asked before each
 * search (it should return the same scorer until a different one is wanted).
 */
class LocalSearch(private val cloud: LedCloud, private val sensorOrientation: Int, private val scorer: () -> PoseScorer) {
    private var tracker: PassiveTracker? = null
    private var w = 0
    private var h = 0
    private var f = 0.0

    fun run(frame: SpotFrame, levels: IntArray?, order: IntArray): SearchResult {
        val t0 = System.nanoTime()
        val tr = tracker ?: run {
            w = frame.width
            h = frame.height
            f = frame.fxPx
            val cam = CameraModel(w / 2.0 / f, h / 2.0 / f, sensorOrientation)
            PassiveTracker(cloud, cam, w, h, 1, scorer()).also { tracker = it }
        }
        // The scorer can change between searches (the app's GPU switch).
        val sc = scorer()
        if (tr.scorer !== sc) tr.scorer = sc
        val n = order.size
        val xs = FloatArray(n) { (w / 2.0 + frame.x[order[it]] * f).toFloat() }
        val ys = FloatArray(n) { (h / 2.0 + frame.y[order[it]] * f).toFloat() }
        val pk = FloatArray(n) { frame.peak[order[it]] }
        val step = tr.processSpots(Spots(n, xs, ys, pk), frame.timeNs, frame.rot, levels)
        val fix = step.outcome.fix
        val pose = if (step.accepted && fix != null) fix.pose else null
        return SearchResult(frame, pose, (System.nanoTime() - t0) / 1e6, if (pose != null) step.outcome.reason else step.outcome.reason)
    }

    fun close() {
        tracker?.close()
        runCatching { tracker?.scorer?.close() }
        tracker = null
    }
}

/**
 * Runs each search at once on the caller's thread, but hands the result over only when it would
 * have been ready: [delayNs] after the frame (or, if null, as long after as the search took). For
 * replays and the simulator, where frames come from a file.
 */
class InlineSearchRunner(private val search: LocalSearch, private val delayNs: Long? = null) : SearchRunner {
    private var pending: SearchResult? = null
    private var dueNs = 0L

    /** Total search time (ms) and searches run, for reports. */
    var totalMs = 0.0
        private set
    var searches = 0
        private set

    override val busy: Boolean get() = pending != null

    override fun submit(frame: SpotFrame, levels: IntArray?, order: IntArray): Boolean {
        if (pending != null) return false
        val r = search.run(frame, levels, order)
        totalMs += r.ms
        searches++
        pending = r
        dueNs = frame.timeNs + (delayNs ?: (r.ms * 1e6).toLong())
        return true
    }

    override fun poll(nowNs: Long): SearchResult? {
        val p = pending ?: return null
        if (nowNs < dueNs) return null
        pending = null
        return p
    }

    override fun close() = search.close()
}

/**
 * Runs each search on its own thread (the app's: a search takes about 80 ms on the phone, and
 * tracking must not wait for it). The [search] and its scorer live on that thread only; a GPU
 * scorer creates its GL context there on first use.
 */
class ThreadSearchRunner(private val search: LocalSearch, threadName: String = "Flashlight2Search") : SearchRunner {
    private val executor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, threadName).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
        }
    @Volatile private var running = false
    @Volatile private var done: SearchResult? = null

    /** Called on the search thread before each search (e.g. a performance hint, a scorer swap). */
    @Volatile var beforeSearch: (() -> Unit)? = null

    /** Called on the search thread with each search's time (ns), e.g. for a performance hint. */
    @Volatile var afterSearch: ((Long) -> Unit)? = null

    var searches = 0
        private set
    @Volatile var lastMs = 0.0
        private set

    override val busy: Boolean get() = running || done != null

    override fun submit(frame: SpotFrame, levels: IntArray?, order: IntArray): Boolean {
        if (busy) return false
        running = true
        searches++
        try {
            executor.execute {
                val t0 = System.nanoTime()
                val r =
                    try {
                        beforeSearch?.invoke()
                        search.run(frame, levels, order)
                    } catch (t: Throwable) {
                        SearchResult(frame, null, (System.nanoTime() - t0) / 1e6, "search failed: ${t.message}")
                    }
                lastMs = r.ms
                afterSearch?.invoke(System.nanoTime() - t0)
                done = r
                running = false
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            running = false
            return false
        }
        return true
    }

    override fun poll(nowNs: Long): SearchResult? {
        val r = done ?: return null
        done = null
        return r
    }

    /** Runs [block] on the search thread (e.g. to set up or close its GL context). */
    fun onSearchThread(block: () -> Unit) {
        runCatching { executor.execute(block) }
    }

    override fun close() {
        runCatching { executor.execute { search.close() } }
        executor.shutdown()
    }
}
