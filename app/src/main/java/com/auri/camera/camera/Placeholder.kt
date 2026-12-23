package com.auri.camera.camera

import android.graphics.Bitmap
import android.util.Log
import com.auri.camera.engine.ImagePipeline
import com.auri.camera.engine.ImagePipelinePhotos
import com.auri.camera.library.LibraryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Stands for one photo in the Auri Library while it is processed. Only in memory, so an app that is ended leaves nothing
 * behind. The phone's gallery gets finished photos only.
 */
class Placeholder(private val library: LibraryStore, scope: CoroutineScope, shot: Shot, jpeg: ByteArray?, seen: Bitmap?) {
    /** The finished photo gets it, too. */
    val id: String = UUID.randomUUID().toString()

    private val showing = scope.launch(Dispatchers.IO) {
        val small = try {
            preview(shot, jpeg, seen)
        } catch (e: RuntimeException) {
            Log.w("AuriPlaceholder", "no preview", e)
            null
        }
        library.beginDeveloping(id, small)
    }

    /** The photo is saved or lost. */
    suspend fun end() {
        // It must not appear after it was taken away
        showing.cancelAndJoin()
        library.endDeveloping(id)
    }

    private companion object {
        const val EDGE = 360

        /** The framed part of the picture. */
        fun preview(shot: Shot, jpeg: ByteArray?, seen: Bitmap?): Bitmap? {
            val source = seen ?: jpeg?.let { ImagePipelinePhotos.decodeUpright(it, 720) } ?: return null
            val r = ImagePipeline.cropToBody(source.width, source.height, shot.params.body)
            val part = Bitmap.createBitmap(source, r.left, r.top, r.width(), r.height())
            val k = EDGE.toDouble() / max(r.width(), r.height())
            return Bitmap.createScaledBitmap(part, max(1, (r.width() * k).roundToInt()), max(1, (r.height() * k).roundToInt()), true)
        }
    }
}
