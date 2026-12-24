package com.recapflow.mm

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Contrast
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlayEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object VideoExporter {

    data class ExportBundle(
        val outputFile: File,
        val preReport: SyncVerificationReport?,
        val postReport: SyncVerificationReport
    )

    suspend fun exportVideo(
        context: Context,
        sourceUri: Uri,
        segments: List<SubtitleSegment>,
        config: ExportConfig,
        cacheDir: File,
        sourceSyncMap: SourceSyncMap? = null
    ): File = exportVideoWithReport(context, sourceUri, segments, config, cacheDir, sourceSyncMap).outputFile

    suspend fun exportVideoWithReport(
        context: Context,
        sourceUri: Uri,
        segments: List<SubtitleSegment>,
        config: ExportConfig,
        cacheDir: File,
        sourceSyncMap: SourceSyncMap? = null
    ): ExportBundle {
        val outFile = File(cacheDir, "RecapFlow_MM_${System.currentTimeMillis()}.mp4")
        val (width, height, _) = probeVideoMeta(context, sourceUri)
        val syncMap = sourceSyncMap ?: AudioExtractor.probeTrackSyncMap(context, sourceUri)
        val videoDurationUs = syncMap.videoDurationUs.coerceAtLeast(1_000_000L)
        val typeface = ResourcesCompat.getFont(context, config.font.fontResId) ?: Typeface.DEFAULT_BOLD

        // Route ALL 4 speech modes (RECAP, TRANSLATE_RECAP, DUBBING, VIDEO_TRANSLATE)
        // through ONE shared SyncTimelineEngine (removes prior VIDEO_TRANSLATE bypass!).
        var masterDubFile: File? = null
        var subtitleSegments = segments
        var preReport: SyncVerificationReport? = null
        val useSharedSyncEngine = config.mode != AppMode.SUBTITLE
        if (useSharedSyncEngine) {
            val speedRatio = (config.voiceSpeed / config.voiceBakedSpeed).coerceIn(0.8f, 1.5f)
            val includeBgMix = config.keepOriginalAudio && config.originalVolume > 0.01f
            val bgMix = if (includeBgMix) {
                SyncTimelineEngine.BackgroundMixConfig(
                    sourceUri = sourceUri,
                    mode = config.mode,
                    keepOriginalAudio = true,
                    originalVolume = config.originalVolume,
                    useMidChannelAttenuation = config.mode == AppMode.VIDEO_TRANSLATE
                )
            } else null

            val built = SyncTimelineEngine.buildSyncedTimeline(
                segments = segments,
                videoDurationUs = videoDurationUs,
                speedRatio = speedRatio,
                mode = config.mode,
                outWavFile = File(cacheDir, "master_dub.wav"),
                context = context,
                backgroundMix = bgMix,
                sourceUri = sourceUri
            )
            preReport = SyncVerifier.verifyPreExport(syncMap, built, segments)
            if (!preReport.passed) {
                throw IllegalStateException("Pre-export sync verification failed: ${preReport.errors.joinToString("; ")}")
            }
            masterDubFile = built.masterWavFile
            subtitleSegments = built.syncedSubtitles
        }

        // Split long Burmese paragraphs into crisp 1-2 line subtitle chunks
        val displayChunks = splitIntoShortSubtitleChunks(subtitleSegments)

        val videoEffects = mutableListOf<Effect>()

        // Apply mirror + cropZoom + cropX/cropY + dynamic Ken Burns Pan-Zoom when Visual Remix Shield is ON
        val baseZoom = config.cropZoom.coerceIn(1.0f, 2.5f)
        val baseTx = (config.cropX * 2f).coerceIn(-0.85f, 0.85f)
        val baseTy = (-config.cropY * 2f).coerceIn(-0.85f, 0.85f)

        if (config.visualRemixShield || config.mirror || baseZoom != 1.0f || baseTx != 0f || baseTy != 0f) {
            videoEffects.add(
                MatrixTransformation { presentationTimeUs ->
                    val tSec = presentationTimeUs / 1_000_000.0
                    val dynZoom = if (config.visualRemixShield) {
                        // Subtle breathing Ken Burns zoom (1.05x <-> 1.095x) to break static frame hashes
                        1.05f + 0.045f * (0.5f + 0.5f * kotlin.math.sin(tSec * 0.65).toFloat())
                    } else 1.0f
                    val dynPanX = if (config.visualRemixShield) {
                        0.025f * kotlin.math.sin(tSec * 0.42).toFloat()
                    } else 0f
                    val dynPanY = if (config.visualRemixShield) {
                        0.015f * kotlin.math.cos(tSec * 0.37).toFloat()
                    } else 0f
                    val z = baseZoom * dynZoom
                    val sx = if (config.mirror) -z else z
                    val sy = z
                    val tx = (baseTx + dynPanX).coerceIn(-0.85f, 0.85f)
                    val ty = (baseTy + dynPanY).coerceIn(-0.85f, 0.85f)
                    Matrix().apply {
                        postScale(sx, sy)
                        postTranslate(tx, ty)
                    }
                }
            )
        }

        if (config.visualRemixShield) {
            videoEffects.add(Contrast(0.06f))
            videoEffects.add(HslAdjustment.Builder().adjustSaturation(5f).build())
        }

        if (config.blurBoxes.isNotEmpty()) {
            videoEffects.add(RegionalBlurGlEffect(config.blurBoxes))
        }

        val subtitleOverlay = TimedBurmeseSubtitleOverlay(context, width, height, displayChunks, typeface, config)
        videoEffects.add(OverlayEffect(ImmutableList.of(subtitleOverlay)))

        // Original audio is already mixed inside master_dub.wav for speech modes when enabled;
        // only SUBTITLE mode keeps raw original audio directly from the source video track.
        val keepOrig = config.mode == AppMode.SUBTITLE || masterDubFile == null
        val mainItem = MediaItem.fromUri(sourceUri)
        val editedMain = EditedMediaItem.Builder(mainItem)
            .setRemoveAudio(!keepOrig)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val sequences = mutableListOf<EditedMediaItemSequence>()
        sequences.add(EditedMediaItemSequence(listOf(editedMain)))

        if (masterDubFile != null && masterDubFile.exists()) {
            val dubItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(masterDubFile)))
                .build()
            sequences.add(EditedMediaItemSequence(listOf(dubItem)))
        }

        val composition = Composition.Builder(sequences).build()

        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val transformer = Transformer.Builder(context)
                    .setLooper(Looper.getMainLooper())
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    })
                    .build()
                transformer.start(composition, outFile.absolutePath)
                cont.invokeOnCancellation {
                    transformer.cancel()
                    try { if (outFile.exists()) outFile.delete() } catch (_: Exception) {}
                }
            }
        }

        val postReport = SyncVerifier.verifyPostExport(context, outFile, syncMap)
        saveToMoviesGallery(context, outFile)
        return ExportBundle(outFile, preReport, postReport)
    }

    /**
     * Breaks long Burmese recap narration paragraphs into clean 1-2 line chunks
     * distributed proportionally across each segment's startMs..endMs.
     */
    private fun splitIntoShortSubtitleChunks(segments: List<SubtitleSegment>): List<SubtitleSegment> {
        val out = mutableListOf<SubtitleSegment>()
        var idx = 0
        for (seg in segments) {
            val text = seg.burmeseText.trim()
            if (text.isEmpty()) continue
            val maxChars = 48
            if (text.length <= maxChars) {
                out.add(seg.copy(index = idx++))
                continue
            }
            // Prefer splitting at Burmese sentence boundary (။) or spaces
            val rawParts = text.split(Regex("""(?<=။)|(?<=\.)"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val chunks = mutableListOf<String>()
            for (part in rawParts) {
                if (part.length <= maxChars) {
                    chunks.add(part)
                } else {
                    val words = part.split(" ").filter { it.isNotBlank() }
                    val buf = StringBuilder()
                    for (w in words) {
                        if (buf.isNotEmpty() && buf.length + 1 + w.length > maxChars) {
                            chunks.add(buf.toString())
                            buf.clear()
                        }
                        if (buf.isNotEmpty()) buf.append(" ")
                        buf.append(w)
                    }
                    if (buf.isNotEmpty()) chunks.add(buf.toString())
                }
            }
            if (chunks.isEmpty()) {
                out.add(seg.copy(index = idx++))
                continue
            }
            val totalLen = chunks.sumOf { it.length.coerceAtLeast(1) }.toFloat()
            val totalDur = (seg.endMs - seg.startMs).coerceAtLeast(1000L)
            var cursor = seg.startMs
            for ((ci, ch) in chunks.withIndex()) {
                val frac = ch.length.coerceAtLeast(1) / totalLen
                val end = if (ci == chunks.lastIndex) seg.endMs else (cursor + (totalDur * frac).toLong())
                out.add(seg.copy(index = idx++, startMs = cursor, endMs = maxOf(end, cursor + 500L), burmeseText = ch))
                cursor = maxOf(end, cursor + 500L)
            }
        }
        return out
    }

    fun probeVideoMeta(context: Context, uri: Uri): Triple<Int, Int, Long> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 10_000L
            if (rot == 90 || rot == 270) Triple(rawH, rawW, dur) else Triple(rawW, rawH, dur)
        } catch (_: Exception) { Triple(1280, 720, 10_000L) } finally { retriever.release() }
    }

    private fun saveToMoviesGallery(context: Context, file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/RecapFlowMM")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
        }
    }
}

private class TimedBurmeseSubtitleOverlay(
    context: Context,
    private val width: Int,
    private val height: Int,
    private val segments: List<SubtitleSegment>,
    private val typeface: Typeface,
    private val config: ExportConfig
) : BitmapOverlay() {

    private var lastText: String? = null
    private var lastSegIdx: Int = 0
    private val sortedSegments: List<SubtitleSegment> = segments.sortedBy { it.startMs }
    private val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val logoBitmap: Bitmap? = config.logoUri?.let { uriStr ->
        try {
            val uri = Uri.parse(uriStr)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxDim / sample > 512) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Exception) { null }
    }

    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, height * 0.78f, 0f, height.toFloat(),
            Color.argb(220, 15, 23, 42),
            Color.argb(245, 9, 12, 18),
            Shader.TileMode.CLAMP
        )
    }

    private val blurBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 10, 14, 24)
        style = Paint.Style.FILL
    }

    private val subBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(195, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = config.subtitleColor.hex.toInt()
        // Slightly more compact text size for clean 1-2 line subtitles
        textSize = (width * 0.058f) * (config.fontSizeSp / 20f)
        this.typeface = typeface
        setShadowLayer(6f, 0f, 3f, Color.BLACK)
    }

    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 5f
        textSize = textPaint.textSize
        this.typeface = typeface
    }

    private fun findActiveText(ms: Long): String {
        val n = sortedSegments.size
        if (n == 0) return ""
        // Fast O(1) path: check cached index and its immediate neighbor
        var i = lastSegIdx.coerceIn(0, n - 1)
        val cur = sortedSegments[i]
        if (ms in cur.startMs..cur.endMs) return cur.burmeseText
        if (ms > cur.endMs) {
            while (i + 1 < n && sortedSegments[i + 1].endMs < ms) i++
            if (i + 1 < n) {
                val next = sortedSegments[i + 1]
                if (ms in next.startMs..next.endMs) {
                    lastSegIdx = i + 1
                    return next.burmeseText
                }
            }
            lastSegIdx = i
            return ""
        }
        // Backward seek: binary search
        var lo = 0
        var hi = i
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = sortedSegments[mid]
            if (ms < s.startMs) hi = mid - 1
            else if (ms > s.endMs) lo = mid + 1
            else {
                lastSegIdx = mid
                return s.burmeseText
            }
        }
        lastSegIdx = lo.coerceIn(0, n - 1)
        return ""
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val ms = presentationTimeUs / 1000L
        val active = if (config.autoSubtitle) findActiveText(ms) else ""
        if (active == lastText) return bitmap
        lastText = active

        bitmap.eraseColor(Color.TRANSPARENT)

        // Clean export: NO yellow rectangle border drawn on final video!
        if (config.coverOldSub) {
            canvas.drawRect(RectF(0f, height * 0.80f, width.toFloat(), height.toFloat()), coverPaint)
        }
        // Blur boxes are rendered by RegionalBlurGlEffect directly on the real video pixels (frosted glass blur, no black bar!)
        logoBitmap?.let { logo ->
            val targetW = width * config.logoSizeFrac.coerceIn(0.08f, 0.45f)
            val aspect = logo.height.toFloat() / logo.width.toFloat().coerceAtLeast(1f)
            val targetH = targetW * aspect
            val lx = (width * config.logoXFrac).coerceIn(0f, (width - targetW).coerceAtLeast(0f))
            val ly = (height * config.logoYFrac).coerceIn(0f, (height - targetH).coerceAtLeast(0f))
            canvas.drawBitmap(logo, null, RectF(lx, ly, lx + targetW, ly + targetH), null)
        }

        if (active.isNotBlank()) {
            val textWidth = (width * config.subBoxWFrac.coerceIn(0.32f, 0.94f)).toInt().coerceAtLeast(100)
            val strokeLayout = StaticLayout.Builder.obtain(active, 0, active.length, strokePaint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(4f, 1.15f).build()
            val fillLayout = StaticLayout.Builder.obtain(active, 0, active.length, textPaint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(4f, 1.15f).build()

            val xCenter = width * config.subPosXFrac
            val xLeft = (xCenter - textWidth / 2f).coerceIn(12f, width - textWidth - 12f)
            val yPos = (height * config.subPosYFrac) - (fillLayout.height / 2f)
            val clampedY = yPos.coerceIn(height * 0.08f, height * 0.92f - fillLayout.height)

            if (config.subtitleBg == SubtitleBgOption.BLACK_BOX) {
                canvas.drawRoundRect(
                    RectF(xLeft - 18f, clampedY - 8f, xLeft + textWidth + 18f, clampedY + fillLayout.height + 8f),
                    14f, 14f, subBoxPaint
                )
            }
            canvas.save()
            canvas.translate(xLeft, clampedY)
            strokeLayout.draw(canvas)
            fillLayout.draw(canvas)
            canvas.restore()
        }
        return bitmap
    }
}


/**
 * True GPU frosted-glass blur over each BlurBox region (works across ALL 5 tools).
 * Samples and strongly blurs the ACTUAL video frame underneath each box so original
 * subtitles become completely unreadable soft blurred color matching the scene — no harsh black bar!
 */
@UnstableApi
private class RegionalBlurGlEffect(
    private val boxes: List<BlurBox>
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return RegionalBlurShaderProgram(boxes.take(6), useHdr)
    }
}

@UnstableApi
private class RegionalBlurShaderProgram(
    private val boxes: List<BlurBox>,
    useHighPrecisionColorComponents: Boolean
) : BaseGlShaderProgram(useHighPrecisionColorComponents, 1) {

    private val glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
    private val identityMatrix = GlUtil.create4x4IdentityMatrix()
    private var outputSize = Size(1280, 720)

    init {
        glProgram.setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
        )
        glProgram.setFloatsUniform("uTransformationMatrix", identityMatrix)
        glProgram.setFloatsUniform("uTexTransformationMatrix", identityMatrix)
        glProgram.setIntUniform("uBoxCount", boxes.size)
        for (i in 0 until 6) {
            val arr = if (i < boxes.size) {
                val b = boxes[i]
                // Convert Android top-origin (y=0 top) to OpenGL bottom-origin (y=0 bottom)
                val left = b.xFrac.coerceIn(0f, 1f)
                val right = (b.xFrac + b.wFrac).coerceIn(left, 1f)
                val bottom = (1f - (b.yFrac + b.hFrac)).coerceIn(0f, 1f)
                val top = (1f - b.yFrac).coerceIn(bottom, 1f)
                floatArrayOf(left, bottom, right, top)
            } else {
                floatArrayOf(0f, 0f, 0f, 0f)
            }
            glProgram.setFloatsUniform("uBox$i", arr)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        outputSize = Size(inputWidth, inputHeight)
        return outputSize
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        glProgram.use()
        glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        glProgram.setFloatsUniform(
            "uResolution",
            floatArrayOf(outputSize.width.toFloat().coerceAtLeast(1f), outputSize.height.toFloat().coerceAtLeast(1f))
        )
        glProgram.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun release() {
        super.release()
        glProgram.delete()
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
in vec4 aFramePosition;
uniform mat4 uTransformationMatrix;
uniform mat4 uTexTransformationMatrix;
out vec2 vTexSamplingCoord;
void main() {
    gl_Position = uTransformationMatrix * aFramePosition;
    vec4 texturePosition = vec4(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5, 0.0, 1.0);
    vTexSamplingCoord = (uTexTransformationMatrix * texturePosition).xy;
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
in vec2 vTexSamplingCoord;
uniform sampler2D uTexSampler;
uniform vec2 uResolution;
uniform int uBoxCount;
uniform vec4 uBox0;
uniform vec4 uBox1;
uniform vec4 uBox2;
uniform vec4 uBox3;
uniform vec4 uBox4;
uniform vec4 uBox5;
out vec4 fragColor;

float boxMask(vec2 uv, vec4 b, vec2 feather) {
    if (b.z <= b.x || b.w <= b.y) return 0.0;
    float mx = smoothstep(b.x, b.x + feather.x, uv.x) * (1.0 - smoothstep(b.z - feather.x, b.z, uv.x));
    float my = smoothstep(b.y, b.y + feather.y, uv.y) * (1.0 - smoothstep(b.w - feather.y, b.w, uv.y));
    return mx * my;
}

void main() {
    vec4 baseColor = texture(uTexSampler, vTexSamplingCoord);
    vec2 feather = vec2(10.0) / uResolution;
    float mask = 0.0;
    if (uBoxCount > 0) mask = max(mask, boxMask(vTexSamplingCoord, uBox0, feather));
    if (uBoxCount > 1) mask = max(mask, boxMask(vTexSamplingCoord, uBox1, feather));
    if (uBoxCount > 2) mask = max(mask, boxMask(vTexSamplingCoord, uBox2, feather));
    if (uBoxCount > 3) mask = max(mask, boxMask(vTexSamplingCoord, uBox3, feather));
    if (uBoxCount > 4) mask = max(mask, boxMask(vTexSamplingCoord, uBox4, feather));
    if (uBoxCount > 5) mask = max(mask, boxMask(vTexSamplingCoord, uBox5, feather));

    if (mask <= 0.001) {
        fragColor = baseColor;
        return;
    }

    vec2 radius = vec2(26.0) / uResolution;
    vec4 sum = baseColor;
    float count = 1.0;
    const float Pi = 6.28318530718;
    for (int d = 0; d < 12; d++) {
        float angle = (Pi * float(d)) / 12.0;
        vec2 dir = vec2(cos(angle), sin(angle));
        for (int q = 1; q <= 3; q++) {
            float f = float(q) / 3.0;
            vec2 sampleUv = clamp(vTexSamplingCoord + dir * radius * f, vec2(0.001), vec2(0.999));
            sum += texture(uTexSampler, sampleUv);
            count += 1.0;
        }
    }
    vec4 blurred = sum / count;
    // Soft frosted tint so even bright white Chinese text disappears smoothly without a black bar
    vec3 frosted = mix(blurred.rgb, vec3(0.08, 0.11, 0.17), 0.18);
    fragColor = vec4(mix(baseColor.rgb, frosted, mask), baseColor.a);
}
"""
    }
}
