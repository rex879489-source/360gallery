package com.photosphere360.viewer.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class TiledSphereRenderer(
    private val file: File,
    private val glView: GLSurfaceView,
    private val onLoadProgress: (loadedTiles: Int, totalTiles: Int) -> Unit,
    private val onLoadError: (String) -> Unit
) : GLSurfaceView.Renderer {

    private data class TileSpec(
        val index: Int,
        val rect: Rect,
        val padLeft: Int,
        val padTop: Int,
        val padRight: Int,
        val padBottom: Int,
        val uMin: Float,
        val uMax: Float,
        val vMin: Float,
        val vMax: Float,
        val decodedWidth: Int,
        val decodedHeight: Int,
        val tileWidth: Int,
        val tileHeight: Int
    )

    private class TileMesh(
        val vertexBuffer: FloatBuffer,
        val texBuffer: FloatBuffer,
        val indexBuffer: ShortBuffer,
        val indexCount: Int,
        var textureId: Int = 0
    )

    @Volatile
    var yawDeg: Float = 0f

    @Volatile
    var pitchDeg: Float = 0f

    @Volatile
    var fovDeg: Float = DEFAULT_FOV

    @Volatile
    private var isDestroyed = false

    private var program = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uMvpMatrixLoc = -1
    private var uTextureLoc = -1

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private var viewportWidth = 1
    private var viewportHeight = 1
    private var maxTextureSize = 4096
    private var maxAnisotropy = 1f

    private val tileMeshes = mutableListOf<TileMesh>()
    private var loadScope: CoroutineScope? = null
    private var loadJob: Job? = null

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)

        val maxSizeArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxSizeArr, 0)
        maxTextureSize = max(1024, maxSizeArr[0])

        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        if (extensions.contains("GL_EXT_texture_filter_anisotropic")) {
            val anisoArr = FloatArray(1)
            GLES30.glGetFloatv(GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT, anisoArr, 0)
            maxAnisotropy = min(8f, max(1f, anisoArr[0]))
        }

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES30.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES30.glGetAttribLocation(program, "aTexCoord")
        uMvpMatrixLoc = GLES30.glGetUniformLocation(program, "uMvpMatrix")
        uTextureLoc = GLES30.glGetUniformLocation(program, "uTexture")

        clearTilesOnGlThread()
        startLoadingTiles()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = max(1, width)
        viewportHeight = max(1, height)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (program == 0 || tileMeshes.isEmpty()) return

        val aspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        Matrix.perspectiveM(projMatrix, 0, fovDeg, aspect, 0.05f, 10f)

        val yawRad = Math.toRadians(yawDeg.toDouble())
        val pitchRad = Math.toRadians(pitchDeg.toDouble())

        val lx = (cos(pitchRad) * sin(yawRad)).toFloat()
        val ly = sin(pitchRad).toFloat()
        val lz = (-cos(pitchRad) * cos(yawRad)).toFloat()

        Matrix.setLookAtM(
            viewMatrix, 0,
            0f, 0f, 0f,
            lx, ly, lz,
            0f, 1f, 0f
        )
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(uTextureLoc, 0)

        GLES30.glEnableVertexAttribArray(aPositionLoc)
        GLES30.glEnableVertexAttribArray(aTexCoordLoc)

        for (tile in tileMeshes) {
            if (tile.textureId == 0) continue
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tile.textureId)

            tile.vertexBuffer.position(0)
            GLES30.glVertexAttribPointer(aPositionLoc, 3, GLES30.GL_FLOAT, false, 0, tile.vertexBuffer)

            tile.texBuffer.position(0)
            GLES30.glVertexAttribPointer(aTexCoordLoc, 2, GLES30.GL_FLOAT, false, 0, tile.texBuffer)

            tile.indexBuffer.position(0)
            GLES30.glDrawElements(
                GLES30.GL_TRIANGLES,
                tile.indexCount,
                GLES30.GL_UNSIGNED_SHORT,
                tile.indexBuffer
            )
        }

        GLES30.glDisableVertexAttribArray(aPositionLoc)
        GLES30.glDisableVertexAttribArray(aTexCoordLoc)
    }

    fun destroy() {
        isDestroyed = true
        loadJob?.cancel()
        loadScope?.cancel()
        glView.queueEvent {
            clearTilesOnGlThread()
            if (program != 0) {
                GLES30.glDeleteProgram(program)
                program = 0
            }
        }
    }

    private fun clearTilesOnGlThread() {
        if (tileMeshes.isNotEmpty()) {
            val texIds = tileMeshes.map { it.textureId }.filter { it != 0 }.toIntArray()
            if (texIds.isNotEmpty()) {
                GLES30.glDeleteTextures(texIds.size, texIds, 0)
            }
            tileMeshes.clear()
        }
    }

    private fun postProgress(loaded: Int, total: Int) {
        glView.post {
            if (!isDestroyed) onLoadProgress(loaded, total)
        }
    }

    private fun postError(message: String) {
        glView.post {
            if (!isDestroyed) onLoadError(message)
        }
    }

    private fun startLoadingTiles() {
        loadJob?.cancel()
        loadScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        loadScope = scope

        loadJob = scope.launch {
            try {
                val boundsOpts = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
                val imgW = boundsOpts.outWidth
                val imgH = boundsOpts.outHeight
                if (imgW <= 0 || imgH <= 0) {
                    postError("Failed to read image dimensions")
                    return@launch
                }

                // Cap each tile so decodedWidth <= min(maxTextureSize, 2048),
                // ensuring zero downsampling (inSampleSize = 1) even for 16K-24K+ images.
                val maxTileContent = min(maxTextureSize - 2, 2048)
                val cols = max(1, ceil(imgW.toDouble() / maxTileContent).toInt())
                val rows = max(1, ceil(imgH.toDouble() / maxTileContent).toInt())

                val tileW = ceil(imgW.toDouble() / cols).toInt()
                val tileH = ceil(imgH.toDouble() / rows).toInt()

                val specs = ArrayList<TileSpec>(cols * rows)
                var index = 0
                for (row in 0 until rows) {
                    val top = row * tileH
                    val bottom = min((row + 1) * tileH, imgH)
                    if (top >= bottom) continue
                    for (col in 0 until cols) {
                        val left = col * tileW
                        val right = min((col + 1) * tileW, imgW)
                        if (left >= right) continue

                        val padLeft = if (left > 0) 1 else 0
                        val padTop = if (top > 0) 1 else 0
                        val padRight = if (right < imgW) 1 else 0
                        val padBottom = if (bottom < imgH) 1 else 0

                        val rect = Rect(
                            left - padLeft,
                            top - padTop,
                            right + padRight,
                            bottom + padBottom
                        )

                        specs.add(
                            TileSpec(
                                index = index++,
                                rect = rect,
                                padLeft = padLeft,
                                padTop = padTop,
                                padRight = padRight,
                                padBottom = padBottom,
                                uMin = left.toFloat() / imgW.toFloat(),
                                uMax = right.toFloat() / imgW.toFloat(),
                                vMin = top.toFloat() / imgH.toFloat(),
                                vMax = bottom.toFloat() / imgH.toFloat(),
                                decodedWidth = rect.width(),
                                decodedHeight = rect.height(),
                                tileWidth = right - left,
                                tileHeight = bottom - top
                            )
                        )
                    }
                }

                val segsXPerTile = max(10, ceil(72.0 / cols).toInt())
                val segsYPerTile = max(10, ceil(36.0 / rows).toInt())

                val totalTiles = specs.size
                postProgress(0, totalTiles)

                val meshes = specs.map { spec ->
                    buildTileMesh(spec, segsXPerTile, segsYPerTile)
                }

                glView.queueEvent {
                    if (!isDestroyed) {
                        clearTilesOnGlThread()
                        tileMeshes.addAll(meshes)
                    }
                }

                @Suppress("DEPRECATION")
                val decoder = file.inputStream().use { input ->
                    BitmapRegionDecoder.newInstance(input, false)
                } ?: run {
                    postError("Failed to open image decoder")
                    return@launch
                }

                try {
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = 1
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }

                    var loaded = 0
                    for (spec in specs) {
                        ensureActive()
                        if (isDestroyed) break

                        val bitmap = decoder.decodeRegion(spec.rect, decodeOpts)
                        if (bitmap == null) {
                            postError("Failed to decode full-res tile ${spec.index + 1}/$totalTiles")
                            break
                        }

                        val tileIdx = spec.index
                        glView.queueEvent {
                            if (isDestroyed || tileIdx >= tileMeshes.size) {
                                bitmap.recycle()
                                return@queueEvent
                            }
                            val texId = uploadBitmapTexture(bitmap)
                            bitmap.recycle()
                            tileMeshes[tileIdx].textureId = texId
                            glView.requestRender()
                        }

                        loaded++
                        postProgress(loaded, totalTiles)
                    }
                } finally {
                    decoder.recycle()
                }
            } catch (t: Throwable) {
                if (!isDestroyed) {
                    postError(t.message ?: "Error rendering 360 photosphere")
                }
            }
        }
    }

    private fun buildTileMesh(spec: TileSpec, segsX: Int, segsY: Int): TileMesh {
        val cols = segsX + 1
        val rows = segsY + 1
        val vertexCount = cols * rows

        val vertices = FloatArray(vertexCount * 3)
        val texCoords = FloatArray(vertexCount * 2)
        val indices = ShortArray(segsX * segsY * 6)

        var vIdx = 0
        var tIdx = 0

        for (y in 0..segsY) {
            val fy = y.toFloat() / segsY.toFloat()
            val v = spec.vMin + fy * (spec.vMax - spec.vMin)
            val alpha = v * PI
            val sinAlpha = sin(alpha)
            val cosAlpha = cos(alpha)

            val texT = (spec.padTop + fy * spec.tileHeight) / spec.decodedHeight.toFloat()

            for (x in 0..segsX) {
                val fx = x.toFloat() / segsX.toFloat()
                val u = spec.uMin + fx * (spec.uMax - spec.uMin)
                val phi = (u - 0.5) * 2.0 * PI

                val px = (sinAlpha * sin(phi)).toFloat()
                val py = cosAlpha.toFloat()
                val pz = (-sinAlpha * cos(phi)).toFloat()

                vertices[vIdx++] = px
                vertices[vIdx++] = py
                vertices[vIdx++] = pz

                val texS = (spec.padLeft + fx * spec.tileWidth) / spec.decodedWidth.toFloat()
                texCoords[tIdx++] = texS
                texCoords[tIdx++] = texT
            }
        }

        var iIdx = 0
        for (y in 0 until segsY) {
            for (x in 0 until segsX) {
                val topLeft = (y * cols + x).toShort()
                val topRight = (topLeft + 1).toShort()
                val bottomLeft = ((y + 1) * cols + x).toShort()
                val bottomRight = (bottomLeft + 1).toShort()

                indices[iIdx++] = topLeft
                indices[iIdx++] = bottomLeft
                indices[iIdx++] = topRight

                indices[iIdx++] = topRight
                indices[iIdx++] = bottomLeft
                indices[iIdx++] = bottomRight
            }
        }

        val vBuf = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(vertices); position(0) }

        val tBuf = ByteBuffer.allocateDirect(texCoords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(texCoords); position(0) }

        val iBuf = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply { put(indices); position(0) }

        return TileMesh(vBuf, tBuf, iBuf, indices.size)
    }

    private fun uploadBitmapTexture(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val texId = ids[0]
        if (texId == 0) return 0

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR_MIPMAP_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        if (maxAnisotropy > 1f) {
            GLES30.glTexParameterf(
                GLES30.GL_TEXTURE_2D,
                GL_TEXTURE_MAX_ANISOTROPY_EXT,
                maxAnisotropy
            )
        }

        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return texId
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource)
        if (vs == 0 || fs == 0) return 0

        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)

        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            GLES30.glDeleteProgram(prog)
            return 0
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        const val DEFAULT_FOV = 75f
        const val MIN_FOV = 12f
        const val MAX_FOV = 110f

        private const val GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE
        private const val GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FF

        private val VERTEX_SHADER = listOf(
            "#version 300 es",
            "uniform mat4 uMvpMatrix;",
            "in vec3 aPosition;",
            "in vec2 aTexCoord;",
            "out vec2 vTexCoord;",
            "void main() {",
            "    vTexCoord = aTexCoord;",
            "    gl_Position = uMvpMatrix * vec4(aPosition, 1.0);",
            "}"
        ).joinToString("\n")

        private val FRAGMENT_SHADER = listOf(
            "#version 300 es",
            "precision highp float;",
            "uniform sampler2D uTexture;",
            "in vec2 vTexCoord;",
            "out vec4 fragColor;",
            "void main() {",
            "    fragColor = texture(uTexture, vTexCoord);",
            "}"
        ).joinToString("\n")
    }
}
