package com.auri.camera.gpu

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException

/**
 * Shared EGL 1.4+ / 1.5 display and config holder (process-wide, initialized once).
 */
internal object EglDisplayHolder {
    private val lock = Any()
    @Volatile
    private var initialized = false

    lateinit var display: EGLDisplay
        private set
    lateinit var config: EGLConfig
        private set
    var hasSurfacelessExtension: Boolean = false
        private set

    fun ensureInitialized() {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (dpy == EGL14.EGL_NO_DISPLAY) {
                throw GpuException("eglGetDisplay(EGL_DEFAULT_DISPLAY) failed")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(dpy, version, 0, version, 1)) {
                GlChecks.checkEgl("eglInitialize")
                throw GpuException("eglInitialize failed")
            }

            val extensions = EGL14.eglQueryString(dpy, EGL14.EGL_EXTENSIONS) ?: ""
            hasSurfacelessExtension = extensions.contains("EGL_KHR_surfaceless_context")

            // Choose an RGBA8 config usable for BOTH window surfaces (PreviewSurface) and pbuffers.
            val cfg = chooseConfig(
                dpy,
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 0,
                    EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
                )
            ) ?: chooseConfig(
                dpy,
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
                )
            ) ?: throw GpuException("No suitable RGBA8 OpenGL ES 3 EGLConfig found")

            display = dpy
            config = cfg
            initialized = true
        }
    }

    private fun chooseConfig(dpy: EGLDisplay, attribs: IntArray): EGLConfig? {
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, num, 0)) {
            return null
        }
        return if (num[0] > 0) configs[0] else null
    }
}

/**
 * Owns one dedicated thread and one EGL 1.4+ / OpenGL ES 3.1+ context (pbuffer or surfaceless).
 *
 * Contexts created with [share] join the same EGL share group so [Lut3D], [GpuImage], and
 * [GpuBuffer] instances produced in one context can be consumed safely in another. Cross-context
 * ordering uses non-blocking producer fences (`glFenceSync` + `glFlush` at batch exit) paired with
 * consumer server-side waits (`glWaitSync` + `glMemoryBarrier`), avoiding CPU stalls or
 * per-dispatch `glFinish`.
 */
class GpuContext(
    val name: String,
    share: GpuContext? = null,
    /** For work that nobody waits for: the viewfinder goes first, where the driver knows such a thing. */
    private val lowPriority: Boolean = false
) : AutoCloseable {

    private val queue = LinkedBlockingQueue<() -> Unit>()
    private val stateLock = Any()
    private var acceptingTasks = true
    private val closeLatch = CountDownLatch(1)

    private val initLatch = CountDownLatch(1)
    private val initError = AtomicReference<Throwable?>(null)

    internal lateinit var eglDisplay: EGLDisplay
        private set
    internal lateinit var eglConfig: EGLConfig
        private set
    internal lateinit var eglContext: EGLContext
        private set
    internal var defaultSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private set
    internal var supportsFloatColorBuffer: Boolean = false
        private set

    private val poolBudget = if (name.contains("preview", ignoreCase = true)) {
        TexturePool.PREVIEW_BUDGET_BYTES
    } else {
        TexturePool.DEFAULT_BUDGET_BYTES
    }
    internal val pool = TexturePool(this, poolBudget)
    private val localShaders = ConcurrentHashMap<String, String>()
    internal lateinit var programCache: ProgramCache
        private set

    // GL-thread-only cross-context synchronization state
    private var runDepth: Int = 0
    private val slotCounter = AtomicLong(0L)
    private var currentBatchSlot = SyncSlot(slotCounter.incrementAndGet(), this)
    private var batchHasExports: Boolean = false
    private val pendingSyncSlots = ArrayDeque<SyncSlot>()
    private val lastWaitedSlotByProducer = IdentityHashMap<GpuContext, Long>()

    private val gpuImpl = GpuImpl()
    private val glThread: Thread

    private val shutdownSentinel: () -> Unit = {}

    init {
        val shareEglContext = share?.awaitReadyContext() ?: EGL14.EGL_NO_CONTEXT
        glThread = Thread({ runEventLoop(shareEglContext) }, "Auri-GPU-$name").apply {
            isDaemon = true
            start()
        }
        initLatch.await()
        initError.get()?.let { throw GpuException("Failed to initialize GpuContext($name)", it) }
    }

    internal fun awaitReadyContext(): EGLContext {
        initLatch.await()
        initError.get()?.let { throw GpuException("Shared GpuContext($name) failed to initialize", it) }
        return eglContext
    }

    internal fun makeDefaultSurfaceCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, defaultSurface, defaultSurface, eglContext)) {
            GlChecks.checkEgl("eglMakeCurrent(default)")
        }
    }

    /** Called on this context's GL thread by [PreviewSurface] before sampling [image]. */
    internal fun syncForeignImageForRead(image: GpuImage) {
        gpuImpl.syncForeignRead(image.writeSync)
        if (image.owner != null && image.owner !== this) {
            image.recordForeignReader(currentBatchSlot)
            batchHasExports = true
        }
    }

    /** Called on this context's GL thread by [CameraTexture] after rendering into [image]. */
    internal fun markImageWritten(image: GpuImage) {
        image.writeSync = currentBatchSlot
        batchHasExports = true
    }

    /**
     * Executes [block] synchronously on this context's GL thread.
     * Re-entrant: calling [run] when already on this context's thread invokes [block] inline.
     *
     * Throws [IllegalStateException] promptly if this context has been closed (including when
     * racing concurrently with [close]).
     */
    fun <T> run(block: Gpu.() -> T): T {
        if (Thread.currentThread() === glThread) {
            // Allow nested re-entrant run() inside an already-executing outer block even if close()
            // was requested concurrently; reject top-level calls after close.
            if (runDepth == 0) {
                synchronized(stateLock) {
                    check(acceptingTasks) { "GpuContext($name) has been closed" }
                }
            }
            return executeOnGlThread(block)
        }
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<T>()
        val errorRef = AtomicReference<Throwable?>()
        enqueueOrThrow {
            try {
                resultRef.set(executeOnGlThread(block))
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await()
        errorRef.get()?.let { throw it }
        return resultRef.get()
    }

    /**
     * Suspends until [block] finishes executing on this context's GL thread.
     *
     * Cancellation safety:
     * - If the calling coroutine is cancelled before [block] begins on the GL thread, [block] is
     *   not executed.
     * - If the coroutine is cancelled while [block] is executing OR after resume before the caller
     *   receives the result, any returned [AutoCloseable] (such as [GpuImage], [Lut3D], or
     *   [GpuBuffer]) is automatically closed.
     * - Collections and tuple wrappers of [AutoCloseable]s ([Iterable], [Array], [Map] keys &
     *   values, [Pair], [Triple], recursively and cycle-safely) are also closed automatically on
     *   cancellation so pooled GPU resources never leak.
     *
     * Throws [IllegalStateException] promptly if this context has been closed (including when
     * racing concurrently with [close]).
     */
    suspend fun <T> submit(block: Gpu.() -> T): T {
        if (Thread.currentThread() === glThread) {
            if (runDepth == 0) {
                synchronized(stateLock) {
                    check(acceptingTasks) { "GpuContext($name) has been closed" }
                }
            }
            return executeOnGlThread(block)
        }
        return suspendCancellableCoroutine { cont ->
            try {
                enqueueOrThrow {
                    if (!cont.isActive) return@enqueueOrThrow
                    val result: T = try {
                        executeOnGlThread(block)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                        return@enqueueOrThrow
                    }
                    // Cover BOTH already-cancelled (during block) AND cancelled-between-resume-and-dispatch!
                    if (!cont.isActive) {
                        closeResultSafely(result)
                    } else {
                        cont.resume(result) { _, value, _ ->
                            closeResultSafely(value)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
    }

    /**
     * Internal helper for [PreviewSurface] and [CameraTexture] to run GL/EGL work on this context's
     * thread without leaking EGL internals into the public [Gpu] interface.
     */
    internal fun <T> runOnGlThread(block: (Gpu) -> T): T = run { block(this) }

    /**
     * Closes this context, drains any tasks already accepted prior to [close], tears down EGL/GL
     * resources, and stops the GL thread. Any subsequent or racing [run]/[submit] calls fail
     * promptly with [IllegalStateException]. Idempotent and safe from any thread.
     */
    override fun close() {
        val enqueuedShutdown = synchronized(stateLock) {
            if (!acceptingTasks) {
                false
            } else {
                acceptingTasks = false
                queue.put(shutdownSentinel)
                true
            }
        }
        if (Thread.currentThread() !== glThread) {
            if (enqueuedShutdown || closeLatch.count > 0L) {
                closeLatch.await()
            }
        }
    }

    private fun enqueueOrThrow(task: () -> Unit) {
        synchronized(stateLock) {
            if (!acceptingTasks) {
                throw IllegalStateException("GpuContext($name) has been closed")
            }
            queue.put(task)
        }
    }

    private fun <T> executeOnGlThread(block: Gpu.() -> T): T {
        runDepth++
        try {
            return gpuImpl.block()
        } finally {
            runDepth--
            if (runDepth == 0 && batchHasExports) {
                sealAndFlushBatch()
            }
        }
    }

    /**
     * Publishes all writes and foreign-read completions from the finishing batch to other contexts
     * in the share group via a non-blocking `glFenceSync` + `glFlush` (zero CPU stall).
     */
    private fun sealAndFlushBatch() {
        if (gpuImpl.hasIntraContextDirtyWrites()) {
            gpuImpl.barrier()
        }
        val sync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES31.glFlush()
        GlChecks.checkGl("sealAndFlushBatch($name)")

        currentBatchSlot.sealOnProducer(sync)
        pendingSyncSlots.addLast(currentBatchSlot)

        // Non-blocking reclamation of older already-signaled sync objects
        while (pendingSyncSlots.isNotEmpty() && pendingSyncSlots.first().tryReclaimOnProducer()) {
            pendingSyncSlots.removeFirst()
        }

        currentBatchSlot = SyncSlot(slotCounter.incrementAndGet(), this)
        batchHasExports = false
    }

    private fun runEventLoop(shareContext: EGLContext) {
        try {
            initEgl(shareContext)
            initLatch.countDown()
        } catch (t: Throwable) {
            initError.set(t)
            initLatch.countDown()
            closeLatch.countDown()
            return
        }

        try {
            while (true) {
                val task = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    val done = synchronized(stateLock) { !acceptingTasks && queue.isEmpty() }
                    if (done) break else continue
                }
                if (task === shutdownSentinel) {
                    break
                }
                task.invoke()
            }
        } finally {
            cleanupOnGlThread()
            closeLatch.countDown()
        }
    }

    private fun cleanupOnGlThread() {
        try {
            while (pendingSyncSlots.isNotEmpty()) {
                pendingSyncSlots.removeFirst().destroyOnProducer()
            }
            currentBatchSlot.destroyOnProducer()
            gpuImpl.releaseInternalResources()
            pool.destroyAllOnGlThread()
            programCache.clearOnGlThread()
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (defaultSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, defaultSurface)
                defaultSurface = EGL14.EGL_NO_SURFACE
            }
            EGL14.eglDestroyContext(eglDisplay, eglContext)
        } catch (_: Throwable) {
            // Best-effort teardown
        }
    }

    private fun initEgl(shareContext: EGLContext) {
        EglDisplayHolder.ensureInitialized()
        eglDisplay = EglDisplayHolder.display
        eglConfig = EglDisplayHolder.config

        // Request OpenGL ES 3.1+ explicitly (EGL 1.5 / EGL_KHR_create_context minor version = 1),
        // falling back to EGL_CONTEXT_CLIENT_VERSION = 3 if the driver rejects the minor attribute.
        val attribs31 = intArrayOf(
            EGL_CONTEXT_MAJOR_VERSION_KHR, 3,
            EGL_CONTEXT_MINOR_VERSION_KHR, 1,
            *if (lowPriority && EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS).orEmpty().contains("EGL_IMG_context_priority")) intArrayOf(EGL_CONTEXT_PRIORITY_LEVEL_IMG, EGL_CONTEXT_PRIORITY_LOW_IMG)
            else intArrayOf(),
            EGL14.EGL_NONE
        )
        var ctx = EGL14.eglCreateContext(eglDisplay, eglConfig, shareContext, attribs31, 0)
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglGetError()
            val attribs30 = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
            )
            ctx = EGL14.eglCreateContext(eglDisplay, eglConfig, shareContext, attribs30, 0)
        }
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
            GlChecks.checkEgl("eglCreateContext")
            throw GpuException("Failed to create OpenGL ES 3.1 EGLContext for '$name'")
        }
        eglContext = ctx

        // Prefer a 1x1 pbuffer (universally reliable across Adreno, Mali, and emulators), falling
        // back to EGL_KHR_surfaceless_context if pbuffer creation fails.
        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        val pbuf = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        defaultSurface = if (pbuf != null && pbuf != EGL14.EGL_NO_SURFACE) {
            pbuf
        } else if (EglDisplayHolder.hasSurfacelessExtension) {
            EGL14.eglGetError()
            EGL14.EGL_NO_SURFACE
        } else {
            GlChecks.checkEgl("eglCreatePbufferSurface")
            throw GpuException("Unable to create pbuffer or surfaceless EGL surface")
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, defaultSurface, defaultSurface, eglContext)) {
            GlChecks.checkEgl("eglMakeCurrent")
            throw GpuException("eglMakeCurrent failed for '$name'")
        }

        val major = IntArray(1)
        val minor = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
        GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
        if (major[0] < 3 || (major[0] == 3 && minor[0] < 1)) {
            throw GpuException("OpenGL ES 3.1 required, but driver created ES ${major[0]}.${minor[0]}")
        }

        val glExt = GLES31.glGetString(GLES31.GL_EXTENSIONS) ?: ""
        supportsFloatColorBuffer =
            glExt.contains("GL_EXT_color_buffer_float") || glExt.contains("GL_EXT_color_buffer_half_float")

        programCache = ProgramCache(::resolveShaderSource)
        GlChecks.checkGl("initEgl($name)")
    }

    private fun resolveShaderSource(shaderName: String): String {
        val normalized = if (shaderName.endsWith(".comp")) shaderName else "$shaderName.comp"
        localShaders[shaderName]?.let { return it }
        localShaders[normalized]?.let { return it }
        globalShaders[shaderName]?.let { return it }
        globalShaders[normalized]?.let { return it }

        val assets = assetManagerRef.get()
            ?: throw GpuException(
                "Shader '$shaderName' not found in memory and GpuContext.init(context) was not called"
            )
        val candidatePaths = listOf(
            if (normalized.startsWith("shaders/")) normalized else "shaders/$normalized",
            normalized
        )
        for (path in candidatePaths) {
            try {
                return assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: IOException) {
                // try next candidate
            }
        }
        throw GpuException("Compute shader '$shaderName' not found in assets (${candidatePaths.joinToString()})")
    }

    private inner class GpuImpl : Gpu {
        private var readbackFbo: Int = 0
        private var readbackSsbo: Int = 0
        private var readbackSsboCapacityBytes: Int = 0
        private val dirtyTextures = HashSet<Int>()
        private val dirtyBuffers = HashSet<Int>()

        fun hasIntraContextDirtyWrites(): Boolean =
            dirtyTextures.isNotEmpty() || dirtyBuffers.isNotEmpty()

        /**
         * Ensures any prior GPU writes/reads from a foreign context in the share group are visible
         * on this context via a non-blocking server-side `glWaitSync` + `glMemoryBarrier`.
         */
        fun syncForeignRead(slot: SyncSlot?) {
            if (slot == null || slot.producer === this@GpuContext) return
            val prevId = lastWaitedSlotByProducer[slot.producer] ?: -1L
            if (slot.id > prevId) {
                slot.waitOnConsumer()
                GLES31.glMemoryBarrier(ALL_MEMORY_BARRIER_BITS)
                lastWaitedSlotByProducer[slot.producer] = slot.id
                GlChecks.checkGl("syncForeignRead(from=${slot.producer.name})")
            }
        }

        override fun image(w: Int, h: Int, fmt: Fmt, linear: Boolean): GpuImage =
            pool.acquire(w, h, fmt, linear, onForeignReaderWait = ::syncForeignRead)

        override fun upload(bitmap: Bitmap): GpuImage {
            val w = bitmap.width
            val h = bitmap.height
            require(w > 0 && h > 0) { "Bitmap must have positive dimensions, got ${w}x${h}" }

            val rgbaBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw GpuException("Failed to convert bitmap (${bitmap.config}) to ARGB_8888")
            }
            val shouldRecycleCopy = rgbaBitmap !== bitmap

            try {
                val byteCount = w * h * 4
                val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
                rgbaBitmap.copyPixelsToBuffer(buf)
                buf.rewind()

                val unpremultiply = rgbaBitmap.isPremultiplied && rgbaBitmap.hasAlpha()
                val out = image(w, h, Fmt.RGBA16F, linear = false)
                upload(w, h, Fmt.RGBA8, buf, linear = false).use { staging ->
                    dispatch(
                        shader = SHADER_RGBA8_TO_RGBA16F,
                        out = listOf(out),
                        inputs = listOf(staging)
                    ) {
                        bool("uUnpremultiply", unpremultiply)
                    }
                    barrier()
                }
                return out
            } finally {
                if (shouldRecycleCopy) rgbaBitmap.recycle()
            }
        }

        override fun upload(w: Int, h: Int, fmt: Fmt, data: ByteBuffer, linear: Boolean): GpuImage {
            val img = image(w, h, fmt, linear)
            val direct = ensureDirectNative(data)
            val remaining = direct.remaining()
            val (glFormat, glType) = when (fmt) {
                Fmt.RGBA8 -> {
                    val need = w * h * 4
                    require(remaining >= need) { "RGBA8 upload needs $need bytes, got $remaining" }
                    GLES31.GL_RGBA to GLES31.GL_UNSIGNED_BYTE
                }
                Fmt.RGBA16F -> {
                    val needFloat = w * h * 16
                    val needHalf = w * h * 8
                    when {
                        remaining >= needFloat -> GLES31.GL_RGBA to GLES31.GL_FLOAT
                        remaining >= needHalf -> GLES31.GL_RGBA to GLES30.GL_HALF_FLOAT
                        else -> throw IllegalArgumentException(
                            "RGBA16F upload needs $needHalf (half) or $needFloat (float) bytes, got $remaining"
                        )
                    }
                }
                Fmt.RGBA32F -> {
                    val need = w * h * 16
                    require(remaining >= need) { "RGBA32F upload needs $need bytes, got $remaining" }
                    GLES31.GL_RGBA to GLES31.GL_FLOAT
                }
                Fmt.R32F -> {
                    val need = w * h * 4
                    require(remaining >= need) { "R32F upload needs $need bytes, got $remaining" }
                    GLES30.GL_RED to GLES31.GL_FLOAT
                }
            }

            GLES31.glPixelStorei(GLES31.GL_UNPACK_ALIGNMENT, 1)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, img.tex)
            GLES31.glTexSubImage2D(
                GLES31.GL_TEXTURE_2D, 0, 0, 0, w, h, glFormat, glType, direct
            )
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
            dirtyTextures.remove(img.tex)
            img.writeSync = currentBatchSlot
            batchHasExports = true
            GlChecks.checkGl("upload(${w}x${h}, $fmt)")
            return img
        }

        override fun uploadFloats(
            w: Int,
            h: Int,
            data: FloatArray,
            fmt: Fmt,
            linear: Boolean
        ): GpuImage {
            val expectedFloats = w * h * fmt.channels
            require(data.size >= expectedFloats) {
                "uploadFloats($fmt) needs $expectedFloats floats, got ${data.size}"
            }
            return if (fmt == Fmt.RGBA8) {
                val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                for (i in 0 until w * h * 4) {
                    val b = (data[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                    buf.put(b.toByte())
                }
                buf.rewind()
                upload(w, h, Fmt.RGBA8, buf, linear)
            } else {
                val buf = ByteBuffer.allocateDirect(expectedFloats * 4).order(ByteOrder.nativeOrder())
                buf.asFloatBuffer().put(data, 0, expectedFloats)
                buf.rewind()
                upload(w, h, fmt, buf, linear)
            }
        }

        override fun download(img: GpuImage): Bitmap {
            check(!img.isClosed) { "Cannot download closed GpuImage" }
            syncForeignRead(img.writeSync)
            ensureTextureVisible(img.tex)

            val w = img.width
            val h = img.height
            val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())

            if (img.format == Fmt.RGBA8) {
                readRgba8TextureToBuffer(img.tex, w, h, pixels)
            } else {
                image(w, h, Fmt.RGBA8, linear = false).use { rgba8 ->
                    dispatch(
                        shader = SHADER_TO_RGBA8,
                        out = listOf(rgba8),
                        inputs = listOf(img)
                    ) {
                        bool("uIsSingleChannel", img.format == Fmt.R32F)
                        bool("uPremultiply", true)
                    }
                    GLES31.glMemoryBarrier(
                        GLES31.GL_FRAMEBUFFER_BARRIER_BIT or GLES31.GL_TEXTURE_UPDATE_BARRIER_BIT
                    )
                    dirtyTextures.remove(rgba8.tex)
                    readRgba8TextureToBuffer(rgba8.tex, w, h, pixels)
                }
            }

            if (img.owner != null && img.owner !== this@GpuContext) {
                img.recordForeignReader(currentBatchSlot)
                batchHasExports = true
            }

            pixels.rewind()
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(pixels)
            return bmp
        }

        private fun readRgba8TextureToBuffer(tex: Int, w: Int, h: Int, out: ByteBuffer) {
            if (readbackFbo == 0) {
                val ids = IntArray(1)
                GLES31.glGenFramebuffers(1, ids, 0)
                readbackFbo = ids[0]
            }
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, readbackFbo)
            GLES31.glFramebufferTexture2D(
                GLES31.GL_FRAMEBUFFER,
                GLES31.GL_COLOR_ATTACHMENT0,
                GLES31.GL_TEXTURE_2D,
                tex,
                0
            )
            val status = GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER)
            if (status != GLES31.GL_FRAMEBUFFER_COMPLETE) {
                GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
                throw GpuException("Readback FBO incomplete: 0x${status.toString(16)}")
            }
            GLES31.glPixelStorei(GLES31.GL_PACK_ALIGNMENT, 1)
            GLES31.glReadPixels(0, 0, w, h, GLES31.GL_RGBA, GLES31.GL_UNSIGNED_BYTE, out)
            GLES31.glFramebufferTexture2D(
                GLES31.GL_FRAMEBUFFER,
                GLES31.GL_COLOR_ATTACHMENT0,
                GLES31.GL_TEXTURE_2D,
                0,
                0
            )
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            GlChecks.checkGl("download(glReadPixels ${w}x${h})")
        }

        override fun downloadFloats(img: GpuImage): FloatArray {
            check(!img.isClosed) { "Cannot downloadFloats from closed GpuImage" }
            syncForeignRead(img.writeSync)
            ensureTextureVisible(img.tex)

            val w = img.width
            val h = img.height
            val floatCount = w * h * 4
            val byteSize = floatCount * 4
            ensureReadbackSsbo(byteSize)

            copyFloats(img, readbackSsbo)

            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, readbackSsbo)
            val mapped = GLES30.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                byteSize,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
                ?: throw GpuException("glMapBufferRange returned null for downloadFloats(${w}x${h})")

            val out = FloatArray(floatCount)
            try {
                mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
            } finally {
                GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
                GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
                if (readbackSsboCapacityBytes > MAX_RETAINED_READBACK_SSBO_BYTES) {
                    releaseReadbackSsbo()
                }
            }
            if (img.owner != null && img.owner !== this@GpuContext) {
                img.recordForeignReader(currentBatchSlot)
                batchHasExports = true
            }
            GlChecks.checkGl("downloadFloats(${w}x${h}, ${img.format})")
            return out
        }

        /** Has the GPU copy [img] into [ssbo] as floats. */
        private fun copyFloats(img: GpuImage, ssbo: Int) {
            val w = img.width
            val h = img.height
            val compiled = programCache.getCompute(SHADER_READBACK_FLOATS)
            GLES31.glUseProgram(compiled.program)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, img.tex)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssbo)
            val u = Uniforms(compiled)
            u.ivec2("uSize", w, h)

            val gx = (w + compiled.localSizeX - 1) / compiled.localSizeX
            val gy = (h + compiled.localSizeY - 1) / compiled.localSizeY
            GLES31.glDispatchCompute(gx, gy, 1)
            GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        }

        override fun downloadLater(img: GpuImage): Readback {
            check(!img.isClosed) { "Cannot downloadLater from closed GpuImage" }
            check(img.owner == null || img.owner === this@GpuContext) { "downloadLater is for pictures of the same context" }
            ensureTextureVisible(img.tex)
            val count = img.width * img.height * 4
            val ids = IntArray(1)
            GLES31.glGenBuffers(1, ids, 0)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ids[0])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, count * 4, null, GLES31.GL_STREAM_READ)
            copyFloats(img, ids[0])
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
            GLES31.glFlush()
            GlChecks.checkGl("downloadLater(${img.width}x${img.height})")
            return object : Readback {
                private var open = true

                override fun take(): FloatArray {
                    check(open) { "taken already" }
                    try {
                        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ids[0])
                        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, count * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
                            ?: throw GpuException("glMapBufferRange returned null for downloadLater")
                        val out = FloatArray(count)
                        mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
                        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
                        return out
                    } finally {
                        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
                        close()
                    }
                }

                override fun close() {
                    if (open) GLES31.glDeleteBuffers(1, ids, 0)
                    open = false
                }
            }
        }

        private fun releaseReadbackSsbo() {
            if (readbackSsbo != 0) {
                GLES31.glDeleteBuffers(1, intArrayOf(readbackSsbo), 0)
                readbackSsbo = 0
                readbackSsboCapacityBytes = 0
            }
        }

        private fun ensureReadbackSsbo(requiredBytes: Int) {
            if (readbackSsbo == 0) {
                val ids = IntArray(1)
                GLES31.glGenBuffers(1, ids, 0)
                readbackSsbo = ids[0]
            }
            if (readbackSsboCapacityBytes < requiredBytes) {
                GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, readbackSsbo)
                GLES31.glBufferData(
                    GLES31.GL_SHADER_STORAGE_BUFFER,
                    requiredBytes,
                    null,
                    GLES30.GL_STREAM_READ
                )
                GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
                readbackSsboCapacityBytes = requiredBytes
                GlChecks.checkGl("ensureReadbackSsbo($requiredBytes)")
            }
        }

        override fun lut3d(size: Int, rgba: ByteBuffer): Lut3D {
            require(size in 2..128) { "Invalid 3D LUT size: $size" }
            val voxelCount = size * size * size
            val direct = ensureDirectNative(rgba)
            val remaining = direct.remaining()

            val (uploadBuf, glType) = when {
                remaining >= voxelCount * 16 -> direct to GLES31.GL_FLOAT
                remaining >= voxelCount * 8 -> direct to GLES30.GL_HALF_FLOAT
                remaining >= voxelCount * 4 -> {
                    val floats = ByteBuffer.allocateDirect(voxelCount * 16).order(ByteOrder.nativeOrder())
                    val fb = floats.asFloatBuffer()
                    val dup = direct.duplicate()
                    for (i in 0 until voxelCount * 4) {
                        fb.put((dup.get().toInt() and 0xFF) / 255.0f)
                    }
                    floats.rewind()
                    floats to GLES31.GL_FLOAT
                }
                else -> throw IllegalArgumentException(
                    "lut3d(size=$size) needs at least ${voxelCount * 4} bytes, got $remaining"
                )
            }

            pool.flushPendingDeletes()
            val ids = IntArray(1)
            GLES31.glGenTextures(1, ids, 0)
            val tex = ids[0]
            if (tex == 0) throw GpuException("glGenTextures failed for Lut3D($size)")

            GLES31.glPixelStorei(GLES31.GL_UNPACK_ALIGNMENT, 1)
            GLES31.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
            GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA16F, size, size, size)
            GLES30.glTexSubImage3D(
                GLES30.GL_TEXTURE_3D,
                0, 0, 0, 0,
                size, size, size,
                GLES31.GL_RGBA,
                glType,
                uploadBuf
            )
            GLES31.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
            GLES31.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
            GLES31.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES31.GL_TEXTURE_WRAP_R, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
            GlChecks.checkGl("lut3d($size)")

            val lut = Lut3D(tex = tex, size = size, onClose = { pool.deferDeleteTexture(it.tex) })
            lut.writeSync = currentBatchSlot
            batchHasExports = true
            return lut
        }

        override fun buffer(byteSize: Int, data: ByteBuffer?): GpuBuffer {
            require(byteSize > 0) { "GpuBuffer byteSize must be positive: $byteSize" }
            pool.flushPendingDeletes()
            val ids = IntArray(1)
            GLES31.glGenBuffers(1, ids, 0)
            val id = ids[0]
            if (id == 0) throw GpuException("glGenBuffers failed for byteSize=$byteSize")
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, id)
            val initBuf = data?.let { ensureDirectNative(it) }
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, byteSize, initBuf, GLES30.GL_DYNAMIC_COPY)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, 0)
            GlChecks.checkGl("buffer($byteSize)")
            val buf = GpuBuffer(id, byteSize, onClose = { pool.deferDeleteBuffer(it.id) })
            buf.writeSync = currentBatchSlot
            batchHasExports = true
            return buf
        }

        override fun dispatch(
            shader: String,
            out: List<GpuImage>,
            inputs: List<Any>,
            uniforms: Uniforms.() -> Unit
        ) {
            require(out.isNotEmpty()) {
                "dispatch('$shader') with implicit workgroup counts requires at least one output GpuImage"
            }
            val compiled = programCache.getCompute(shader)
            val ref = out[0]
            val gx = (ref.width + compiled.localSizeX - 1) / compiled.localSizeX
            val gy = (ref.height + compiled.localSizeY - 1) / compiled.localSizeY
            dispatchCompiled(compiled, out, inputs, gx, gy, 1, uniforms)
        }

        override fun dispatch(
            shader: String,
            out: List<GpuImage>,
            inputs: List<Any>,
            groupsX: Int,
            groupsY: Int,
            groupsZ: Int,
            uniforms: Uniforms.() -> Unit
        ) {
            val compiled = programCache.getCompute(shader)
            dispatchCompiled(compiled, out, inputs, groupsX, groupsY, groupsZ, uniforms)
        }

        private fun dispatchCompiled(
            compiled: CompiledProgram,
            out: List<GpuImage>,
            inputs: List<Any>,
            groupsX: Int,
            groupsY: Int,
            groupsZ: Int,
            uniforms: Uniforms.() -> Unit
        ) {
            require(groupsX > 0 && groupsY > 0 && groupsZ > 0) {
                "Invalid workgroup count (${groupsX}x${groupsY}x${groupsZ}) for '${compiled.name}'"
            }

            // 1. Wait on foreign producer fences (RAW for inputs, WAW for outputs)
            var needsBarrier = false
            for (img in out) {
                syncForeignRead(img.writeSync)
            }
            for (inp in inputs) {
                when (inp) {
                    is GpuImage -> {
                        syncForeignRead(inp.writeSync)
                        if (inp.tex in dirtyTextures) needsBarrier = true
                    }
                    is SampledImage -> {
                        syncForeignRead(inp.image.writeSync)
                        if (inp.image.tex in dirtyTextures) needsBarrier = true
                    }
                    is ReadOnlyImage -> {
                        syncForeignRead(inp.image.writeSync)
                        if (inp.image.tex in dirtyTextures) needsBarrier = true
                    }
                    is Lut3D -> {
                        syncForeignRead(inp.writeSync)
                    }
                    is GpuBuffer -> {
                        syncForeignRead(inp.writeSync)
                        if (inp.id in dirtyBuffers) needsBarrier = true
                    }
                }
            }
            if (needsBarrier) barrier()

            GLES31.glUseProgram(compiled.program)

            // Bind write-only output images to image units 0 .. out.lastIndex
            for (i in out.indices) {
                val img = out[i]
                check(!img.isClosed) { "Output GpuImage[$i] is closed in dispatch('${compiled.name}')" }
                GLES31.glBindImageTexture(
                    i,
                    img.tex,
                    0,
                    false,
                    0,
                    GLES31.GL_WRITE_ONLY,
                    img.format.internalFormat
                )
            }

            var texUnit = 0
            var roImageUnit = out.size
            var ssboUnit = 0
            val filterRestores = ArrayList<Pair<Int, Int>>() // texId -> defaultFilter

            for (inp in inputs) {
                when (inp) {
                    is GpuImage -> {
                        check(!inp.isClosed) { "Input GpuImage is closed in dispatch('${compiled.name}')" }
                        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + texUnit)
                        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, inp.tex)
                        if (inp.owner != null && inp.owner !== this@GpuContext) {
                            inp.recordForeignReader(currentBatchSlot)
                            batchHasExports = true
                        }
                        texUnit++
                    }
                    is SampledImage -> {
                        val img = inp.image
                        check(!img.isClosed) { "Input SampledImage is closed in dispatch('${compiled.name}')" }
                        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + texUnit)
                        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, img.tex)
                        val reqFilter = if (inp.linearFilter) GLES31.GL_LINEAR else GLES31.GL_NEAREST
                        val defFilter = if (img.format.supportsLinearFilter) GLES31.GL_LINEAR else GLES31.GL_NEAREST
                        if (reqFilter != defFilter) {
                            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, reqFilter)
                            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, reqFilter)
                            filterRestores.add(img.tex to defFilter)
                        }
                        if (img.owner != null && img.owner !== this@GpuContext) {
                            img.recordForeignReader(currentBatchSlot)
                            batchHasExports = true
                        }
                        texUnit++
                    }
                    is Lut3D -> {
                        check(!inp.isClosed) { "Input Lut3D is closed in dispatch('${compiled.name}')" }
                        GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + texUnit)
                        GLES31.glBindTexture(GLES30.GL_TEXTURE_3D, inp.tex)
                        texUnit++
                    }
                    is ReadOnlyImage -> {
                        val img = inp.image
                        check(!img.isClosed) { "Input ReadOnlyImage is closed in dispatch('${compiled.name}')" }
                        GLES31.glBindImageTexture(
                            roImageUnit,
                            img.tex,
                            0,
                            false,
                            0,
                            GLES31.GL_READ_ONLY,
                            img.format.internalFormat
                        )
                        if (img.owner != null && img.owner !== this@GpuContext) {
                            img.recordForeignReader(currentBatchSlot)
                            batchHasExports = true
                        }
                        roImageUnit++
                    }
                    is GpuBuffer -> {
                        check(!inp.isClosed) { "Input GpuBuffer is closed in dispatch('${compiled.name}')" }
                        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, ssboUnit, inp.id)
                        dirtyBuffers.add(inp.id)
                        inp.writeSync = currentBatchSlot
                        batchHasExports = true
                        ssboUnit++
                    }
                    else -> throw IllegalArgumentException(
                        "Unsupported dispatch input type ${inp::class.java.name} for '${compiled.name}'"
                    )
                }
            }

            Uniforms(compiled).apply(uniforms)
            GLES31.glDispatchCompute(groupsX, groupsY, groupsZ)

            for (img in out) {
                dirtyTextures.add(img.tex)
                img.writeSync = currentBatchSlot
                batchHasExports = true
            }

            // Restore any overridden texture filters
            if (filterRestores.isNotEmpty()) {
                GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
                for ((texId, defFilter) in filterRestores) {
                    GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, texId)
                    GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, defFilter)
                    GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, defFilter)
                }
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
            }

            GlChecks.checkGl("dispatch(${compiled.name}, ${groupsX}x${groupsY}x${groupsZ})")
        }

        override fun barrier() {
            GLES31.glMemoryBarrier(ALL_MEMORY_BARRIER_BITS)
            dirtyTextures.clear()
            dirtyBuffers.clear()
            GlChecks.checkGl("barrier")
        }

        override fun registerShader(name: String, source: String) {
            localShaders[name] = source
            programCache.invalidate(name)
        }

        override val poolCachedBytes: Long get() = pool.cachedBytes
        override val poolInUseBytes: Long get() = pool.inUseBytes
        override val poolBudgetBytes: Long get() = pool.budgetBytes
        override fun trimPool(targetBytes: Long) {
            pool.trimOnGlThread(targetBytes)
            if (targetBytes == 0L) {
                releaseReadbackSsbo()
            }
        }

        fun ensureTextureVisible(tex: Int) {
            if (tex in dirtyTextures) {
                barrier()
            }
        }

        fun releaseInternalResources() {
            if (readbackFbo != 0) {
                GLES31.glDeleteFramebuffers(1, intArrayOf(readbackFbo), 0)
                readbackFbo = 0
            }
            releaseReadbackSsbo()
            dirtyTextures.clear()
            dirtyBuffers.clear()
        }

        private fun ensureDirectNative(buf: ByteBuffer): ByteBuffer {
            if (buf.isDirect && buf.order() == ByteOrder.nativeOrder()) {
                return buf
            }
            val copy = ByteBuffer.allocateDirect(buf.remaining()).order(ByteOrder.nativeOrder())
            copy.put(buf.duplicate())
            copy.rewind()
            return copy
        }
    }

    companion object {
        private const val EGL_CONTEXT_MAJOR_VERSION_KHR = 0x3098
        private const val EGL_CONTEXT_MINOR_VERSION_KHR = 0x30FB
        private const val EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100
        private const val EGL_CONTEXT_PRIORITY_LOW_IMG = 0x3103
        private const val MAX_RETAINED_READBACK_SSBO_BYTES = 16 * 1024 * 1024

        private const val ALL_MEMORY_BARRIER_BITS =
            GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or
                GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or
                GLES31.GL_SHADER_STORAGE_BARRIER_BIT or
                GLES31.GL_FRAMEBUFFER_BARRIER_BIT or
                GLES31.GL_BUFFER_UPDATE_BARRIER_BIT

        private const val SHADER_RGBA8_TO_RGBA16F = "gpu_rgba8_to_rgba16f.comp"
        private const val SHADER_TO_RGBA8 = "gpu_to_rgba8.comp"
        private const val SHADER_READBACK_FLOATS = "gpu_readback_floats.comp"

        private val assetManagerRef = AtomicReference<AssetManager?>(null)
        private val globalShaders = ConcurrentHashMap<String, String>()

        /**
         * Closes [value] if it is an [AutoCloseable], or recursively closes any [AutoCloseable]
         * elements inside [Iterable], [Array], [Map] (keys & values), [Pair], or [Triple].
         * Cycle-safe and suppresses secondary close failures so every resource is released.
         */
        internal fun closeResultSafely(
            value: Any?,
            visited: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
        ) {
            if (value == null) return
            if (!visited.add(value)) return
            when (value) {
                is AutoCloseable -> {
                    try {
                        value.close()
                    } catch (_: Throwable) {
                        // Best-effort cleanup on coroutine cancellation
                    }
                }
                is Iterable<*> -> {
                    for (item in value) closeResultSafely(item, visited)
                }
                is Array<*> -> {
                    for (item in value) closeResultSafely(item, visited)
                }
                is Map<*, *> -> {
                    for ((k, v) in value) {
                        closeResultSafely(k, visited)
                        closeResultSafely(v, visited)
                    }
                }
                is Pair<*, *> -> {
                    closeResultSafely(value.first, visited)
                    closeResultSafely(value.second, visited)
                }
                is Triple<*, *, *> -> {
                    closeResultSafely(value.first, visited)
                    closeResultSafely(value.second, visited)
                    closeResultSafely(value.third, visited)
                }
            }
        }

        /**
         * Initializes the global [AssetManager] used by [GpuContext] instances to load compute
         * shaders from `assets/shaders/`. Called automatically by `AuriApplication.onCreate()`.
         */
        fun init(context: Context) {
            assetManagerRef.compareAndSet(null, context.applicationContext.assets)
        }

        /**
         * Registers a global in-memory compute shader available to all [GpuContext] instances.
         */
        fun registerGlobalShader(name: String, source: String) {
            globalShaders[name] = source
        }

        /** Primary offscreen GPU context for still-photo capture and grading. */
        val stills: GpuContext by lazy { GpuContext("stills") }

        /** Real-time viewfinder GPU context in the same EGL share group as [stills]. */
        val preview: GpuContext by lazy { GpuContext("preview", share = stills) }
    }
}
