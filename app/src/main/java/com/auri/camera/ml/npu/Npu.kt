package com.auri.camera.ml.npu

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import android.util.Log
import com.auri.camera.BuildConfig
import com.auri.camera.aperture.ApertureDepthEstimator
import com.auri.camera.night.GpuTrial
import com.auri.camera.night.NightDenoiseCore
import com.auri.camera.night.NightNeuralDenoiser
import java.io.File
import java.nio.channels.FileChannel

/** Chips whose neural processor LiteRT can use from an ordinary app. */
internal enum class NpuVendor(val label: String, private val makers: List<String>, private val libraries: List<String>, private val needed: List<String>) {
    MEDIATEK("MediaTek", listOf("mediatek", "mtk"), listOf("libLiteRt.*_MediaTek\\.so"), emptyList()),
    /** Needs Qualcomm's own runtime inside the app as well. */
    QUALCOMM("Qualcomm", listOf("qualcomm", "qti"), listOf("libLiteRt.*_Qualcomm\\.so", "libQnn.*\\.so"), listOf("libQnnHtp.so", "libQnnSystem.so"));

    fun isMaker(name: String) = name.lowercase() in makers

    private fun own(context: Context): List<File> =
        File(context.applicationInfo.nativeLibraryDir).listFiles().orEmpty().filter { f -> libraries.any { Regex(it).matches(f.name) } }

    fun isInstalled(context: Context): Boolean {
        val names = own(context).map { it.name }
        return names.any { "Dispatch" in it } && names.any { "CompilerPlugin" in it } && names.containsAll(needed)
    }

    /** LiteRT takes the first vendor library it finds in a folder, so each vendor gets a folder of links to its own ones. */
    fun libraryFolder(context: Context): File {
        val folder = File(context.noBackupFilesDir, "npu/lib-$name-${Process.myPid()}")
        val siblings = folder.parentFile?.listFiles { f -> f.name.startsWith("lib-") && !File("/proc/${f.name.substringAfterLast('-')}").exists() }
        siblings?.forEach { it.deleteRecursively() }
        folder.mkdirs()
        for (library in own(context)) {
            // The installed folder changes its name with every update
            val link = File(folder, library.name)
            if (runCatching { Os.readlink(link.path) }.getOrNull() == library.path) continue
            link.delete()
            Os.symlink(library.path, link.path)
        }
        return folder
    }

    companion object {
        fun of(context: Context): NpuVendor? {
            if (Build.VERSION.SDK_INT < 31 || Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a") return null
            return entries.find { it.isMaker(Build.SOC_MANUFACTURER) && it.isInstalled(context) }
        }
    }
}

/** Ways past the processor, in the order they are tried. [needsFile]: runs the network in LiteRT's format. */
internal enum class NpuRoute(val label: String, val suffix: String, val needsFile: Boolean = true, val isGpu: Boolean = false) {
    /** The chip maker's own library through LiteRT. */
    LITERT("LiteRT", ""),
    /** Android's Neural Networks API with whatever driver the phone brings. */
    NNAPI("NNAPI", "-nnapi", needsFile = false),
    /** For depth; the night network has a GPU version of its own ([com.auri.camera.night.NightGpuNetwork]). */
    GPU("GPU, 16-bit", "-gpu", isGpu = true),
    /** Slower; for GPUs that get the depth wrong with 16 bits. */
    GPU_EXACT("GPU, 32-bit", "-gpu32", isGpu = true)
}

/** A network that can move to the NPU. */
internal enum class NpuNetwork(val label: String) {
    NIGHT("Night AI"), DEPTH("Depth");

    /** Writes the network in LiteRT's format. */
    fun write(context: Context, file: File) = when (this) {
        NIGHT -> NpuModels.writeNight(context.assets.open(NightNeuralDenoiser.MODEL).use { it.readBytes() }, NightDenoiseCore.TILE / 2, file)
        DEPTH -> {
            val data = context.assets.openFd("$DEPTH_MODEL.onnx_data").use { fd ->
                fd.createInputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.length) }
            }
            val graph = context.assets.open("$DEPTH_MODEL.onnx").use { it.readBytes() }
            NpuModels.writeDepth(graph, data, ApertureDepthEstimator.INPUT_WIDTH, ApertureDepthEstimator.INPUT_HEIGHT, file)
        }
    }

    private companion object {
        const val DEPTH_MODEL = "leica_engine/depth/model_fp16"
    }
}

/**
 * Networks on the phone's neural processor. NPUs and their drivers differ even more than GPUs, so a network runs there
 * only after [NpuTrialService] saw it agree with the processor and beat it, in a process of its own. Until then, and
 * whenever something fails, callers keep the way they had: GPU or processor.
 */
internal object Npu {
    private const val TAG = "AuriNpu"
    /** In the note while a trial runs, and for good when its process died. */
    const val UNFINISHED = "did not finish"

    /** Stands in for the NPU in tests. */
    internal var simulated: ((File) -> NpuModel)? = null

    /** Tests turn it on for the sample drivers of the emulator. */
    internal var nnapi = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    /** Tests turn it off: the emulator's GPU is this computer's processor. */
    internal var gpu = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    /** Counts the switch being turned, so that open sessions notice. */
    @Volatile
    var changes = 0
        private set

    // A file, not a preference: the trial's process must see it too
    private fun off(context: Context) = File(folder(context), "off")
    fun isAllowed(context: Context) = !off(context).exists()

    /** The switch in the settings, for phones whose NPU is weak or faulty. Returns whether it changed. */
    fun allow(context: Context, on: Boolean): Boolean {
        if (isAllowed(context) == on) return false
        if (on) off(context).delete() else off(context).also { it.parentFile?.mkdirs() }.writeText("")
        changes++
        return true
    }

    fun routes(context: Context, network: NpuNetwork) = possible(context, network).filter { it.isGpu || isAllowed(context) }

    /** Also those the user switched off. */
    fun possible(context: Context, network: NpuNetwork): List<NpuRoute> = buildList {
        if (simulated != null || NpuVendor.of(context) != null) add(NpuRoute.LITERT)
        if (nnapi && network == NpuNetwork.NIGHT) add(NpuRoute.NNAPI)
        if (gpu && network == NpuNetwork.DEPTH) addAll(listOf(NpuRoute.GPU, NpuRoute.GPU_EXACT))
    }

    /** Whether there is anything but the processor to try. */
    fun hasRoutes(context: Context) = NpuNetwork.entries.any { routes(context, it).isNotEmpty() }
    private fun isPresent(context: Context) = NpuNetwork.entries.any { n -> possible(context, n).any { !it.isGpu } }

    /** The first route that proved itself. */
    private fun chosen(context: Context, network: NpuNetwork) =
        routes(context, network).find { trial(context, network, it).verdict == GpuTrial.Verdict.FAST }

    /** Whether a route is still to be tried; those behind one that works never are. */
    fun untried(context: Context, network: NpuNetwork): NpuRoute? {
        for (route in routes(context, network)) when (trial(context, network, route).verdict) {
            GpuTrial.Verdict.UNKNOWN -> return route
            GpuTrial.Verdict.REJECTED -> continue
            else -> return null
        }
        return null
    }

    /** Loads [network] on the NPU, or throws. LiteRT needs its [file]. */
    fun load(context: Context, network: NpuNetwork, route: NpuRoute): NpuModel = when (route) {
        NpuRoute.LITERT -> file(context, network).let {
            simulated?.invoke(it) ?: LiteRtModel.onNpu(context, checkNotNull(NpuVendor.of(context)), it, cache(context))
        }
        NpuRoute.NNAPI -> NnapiModel(context)
        NpuRoute.GPU, NpuRoute.GPU_EXACT -> LiteRtModel.onGpu(file(context, network), route == NpuRoute.GPU_EXACT, cache(context))
    }

    private fun folder(context: Context) = File(context.noBackupFilesDir, "npu")
    fun file(context: Context, network: NpuNetwork) = File(folder(context), "${network.name.lowercase()}-${BuildConfig.VERSION_CODE}.tflite")
    fun cache(context: Context) = File(folder(context), "compiled")

    /** What the trial found out; read again on every call because another process writes it. */
    fun trial(context: Context, network: NpuNetwork, route: NpuRoute = NpuRoute.LITERT): GpuTrial {
        val file = File(folder(context), "${network.name.lowercase()}${route.suffix}.txt")
        val store = object : GpuTrial.Store {
            override fun get() = runCatching { file.readText() }.getOrNull()
            override fun put(value: String) {
                file.parentFile?.mkdirs()
                val part = File(file.path + ".part")
                part.outputStream().use {
                    it.write(value.toByteArray())
                    it.fd.sync()
                }
                part.renameTo(file)
            }
        }
        return GpuTrial(store, "${chip()}, ${Build.FINGERPRINT}, ${BuildConfig.VERSION_CODE}")
    }

    fun chip(): String = if (Build.VERSION.SDK_INT < 31) Build.HARDWARE else "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}"

    private fun note(context: Context, network: NpuNetwork) = File(folder(context), "${network.name.lowercase()}-note.txt")

    /** Kept for the report in the settings. */
    fun remark(context: Context, network: NpuNetwork, text: String) {
        Log.i(TAG, "${network.label}: $text")
        runCatching { note(context, network).also { it.parentFile?.mkdirs() }.writeText(text) }
    }

    /** `null` when the NPU is not to be used. Whoever gets a session must [Session.close] it. */
    fun open(context: Context, network: NpuNetwork): Session? {
        val route = chosen(context, network) ?: return null
        if (route.needsFile && !file(context, network).exists()) return null
        val trial = trial(context, network, route)
        return try {
            trial.begin()
            val model = load(context, network, route)
            Session(context, network, route, trial, model)
        } catch (e: Throwable) {
            reject(context, network, trial, e)
            null
        }
    }

    private fun reject(context: Context, network: NpuNetwork, trial: GpuTrial, e: Throwable) {
        Log.e(TAG, network.label, e)
        trial.decide(GpuTrial.Verdict.REJECTED)
        trial.end()
        remark(context, network, "failed in use: $e")
    }

    class Session internal constructor(
        private val context: Context, private val network: NpuNetwork, val route: NpuRoute, private val trial: GpuTrial,
        private val model: NpuModel
    ) : AutoCloseable {
        /** Milliseconds of one run during the trial. */
        val millis get() = trial.millis
        private var closed = false
        private var proven = false

        /** `null` when it failed; the NPU is then left alone until the next update. */
        @Synchronized
        fun run(input: FloatArray): FloatArray? {
            if (closed) return null
            return try {
                // A driver that crashes the app leaves the note from [open] behind. The viewfinder runs too often to
                // write one each time, and never closes its session.
                model.run(input).also { if (network == NpuNetwork.DEPTH && !proven) trial.end().also { proven = true } }
            } catch (e: Throwable) {
                reject(context, network, trial, e)
                close()
                null
            }
        }

        /** The result was wrong. */
        fun reject(reason: String) {
            reject(context, network, trial, IllegalStateException(reason))
            close()
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            trial.end()
            runCatching { model.close() }
        }
    }

    /** For the settings: what runs where, and why. Meant for finding faults, so it says more than it has to. */
    fun report(context: Context): String = buildString {
        append("NPU: ${chip()}").append(if (!isPresent(context)) " (no usable NPU driver)" else if (isAllowed(context)) "" else " (turned off in Settings)")
        for (network in NpuNetwork.entries) append("\n").append(report(context, network))
        if (NpuNetwork.entries.any { UNFINISHED in remarkOn(context, it).orEmpty() }) {
            TrialEnd.describe(context)?.let { append("\nLast NPU trial ended: $it") }
        }
    }

    private fun report(context: Context, network: NpuNetwork): String {
        val route = chosen(context, network)
        val gpu = if (network == NpuNetwork.NIGHT) NightNeuralDenoiser.gpuReport(context) else null
        val runsOn = when {
            // The night network may still prefer a GPU that was measured faster
            route != null -> if (route.isGpu) route.label else "NPU through ${route.label}"
            gpu?.isUsed == true -> "GPU"
            gpu != null && !gpu.isTested -> "GPU if it passes its test at the first Night photo, otherwise processor"
            else -> "processor (ONNX Runtime)"
        }
        fun state(routes: List<NpuRoute>): String {
            val verdicts = routes.map { trial(context, network, it).verdict }
            return when {
                routes.isEmpty() -> "not possible on this phone"
                route in routes -> "in use"
                route != null && GpuTrial.Verdict.REJECTED !in verdicts -> "not tested, a better way was found"
                GpuTrial.Verdict.UNKNOWN in verdicts -> "not tested yet, starts by itself while the camera is open"
                else -> "tested and not used"
            }
        }
        val (gpuRoutes, npuRoutes) = possible(context, network).partition { it.isGpu }
        return buildString {
            append("${network.label}: runs on $runsOn")
            append("\n  NPU: ").append(if (npuRoutes.isEmpty() || isAllowed(context)) state(npuRoutes) else "turned off in Settings")
            append("\n  GPU: ").append(gpu?.text ?: state(gpuRoutes))
            append("\n  Tests: ").append(remarkOn(context, network) ?: "none so far")
            append("\n  Last used: ").append(lastUse(context, network) ?: "not yet")
        }
    }

    private fun remarkOn(context: Context, network: NpuNetwork) = runCatching { note(context, network).readText() }.getOrNull()

    private val uses = java.util.concurrent.ConcurrentHashMap<NpuNetwork, String>()
    private fun usePrefs(context: Context) = context.getSharedPreferences("auri_uses", Context.MODE_PRIVATE)

    /** Notes for the report what a real picture ran on. [keep]: also after a restart; not for the viewfinder's many runs. */
    fun used(context: Context, network: NpuNetwork, runner: String, millis: Long, keep: Boolean) {
        val time = java.text.SimpleDateFormat("d MMM HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val text = "$runner, $millis ms, $time"
        uses[network] = text
        if (keep) usePrefs(context).edit().putString(network.name, text).apply()
    }

    private fun lastUse(context: Context, network: NpuNetwork) = uses[network] ?: usePrefs(context).getString(network.name, null)
}
