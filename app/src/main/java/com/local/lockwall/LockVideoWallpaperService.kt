package com.local.lockwall

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageDecoder
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.view.Surface
import android.view.SurfaceHolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LockVideoWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = LockVideoEngine()

    inner class LockVideoEngine : Engine() {

        private lateinit var keyguardManager: KeyguardManager
        private lateinit var glThread: HandlerThread
        private lateinit var glHandler: Handler

        // Estado
        private var isEngineVisible = false
        private var showVideo = false
        private var hasPlayedThisSession = false
        private var isVideoPrepared = false
        private var hasVideoFrame = false
        private var hasPhotoLoaded = false

        private var loadedVideoTime = 0L
        private var loadedPhotoTime = 0L

        private var screenW = 1
        private var screenH = 1
        private var videoW = 1
        private var videoH = 1
        private var photoW = 1
        private var photoH = 1

        // Mídia
        private var mediaPlayer: MediaPlayer? = null
        private var surfaceTexture: SurfaceTexture? = null
        private var videoSurface: Surface? = null
        private val stMatrix = FloatArray(16)
        private val photoMatrix = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )

        // EGL / OpenGL ES 2.0
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var photoProgram = 0
        private var videoProgram = 0
        private var photoTexId = 0
        private var videoTexId = 0
        private lateinit var vertexBuf: FloatBuffer
        private lateinit var texBuf: FloatBuffer

        private val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> glHandler.post {
                        hasPlayedThisSession = false
                        resetVideoToStart()
                    }
                    Intent.ACTION_SCREEN_ON -> glHandler.post {
                        updateStateAndRender()
                    }
                    Intent.ACTION_USER_PRESENT -> glHandler.post {
                        showVideo = false
                        hasPlayedThisSession = false
                        resetVideoToStart()
                        renderCurrent()
                    }
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            glThread = HandlerThread("LockWallGL").apply { start() }
            glHandler = Handler(glThread.looper)

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenReceiver, filter)
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            glHandler.post {
                initGL(holder)
                reloadMediaIfNeeded()
                updateStateAndRender()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            glHandler.post {
                screenW = width.coerceAtLeast(1)
                screenH = height.coerceAtLeast(1)
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    GLES20.glViewport(0, 0, screenW, screenH)
                    renderCurrent()
                }
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            glHandler.post {
                isEngineVisible = visible
                if (visible) {
                    reloadMediaIfNeeded()
                    updateStateAndRender()
                } else {
                    pauseVideo()
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            val latch = CountDownLatch(1)
            glHandler.post {
                releaseMediaPlayer()
                releaseGL()
                latch.countDown()
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {}
            glThread.quitSafely()
            super.onDestroy()
        }

        // --- Controle de Estado ---

        private fun updateStateAndRender() {
            val locked = keyguardManager.isKeyguardLocked
            showVideo = locked || isPreview

            if (showVideo) {
                if (isEngineVisible && isVideoPrepared && !hasPlayedThisSession) {
                    try {
                        if (mediaPlayer?.isPlaying == false) {
                            mediaPlayer?.start()
                        }
                    } catch (_: Exception) {}
                }
            } else {
                pauseVideo()
            }
            renderCurrent()
        }

        private fun pauseVideo() {
            try {
                if (isVideoPrepared && mediaPlayer?.isPlaying == true) {
                    mediaPlayer?.pause()
                }
            } catch (_: Exception) {}
        }

        private fun resetVideoToStart() {
            val mp = mediaPlayer ?: return
            if (!isVideoPrepared) return
            try {
                if (mp.isPlaying) mp.pause()
                mp.seekTo(0)
            } catch (_: Exception) {}
        }

        // --- Carregamento de Mídia ---

        private fun reloadMediaIfNeeded() {
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return

            val photoFile = File(filesDir, MainActivity.PHOTO_FILENAME)
            if (photoFile.exists() && photoFile.lastModified() != loadedPhotoTime) {
                loadPhotoTexture(photoFile)
            }

            val videoFile = File(filesDir, MainActivity.VIDEO_FILENAME)
            if (videoFile.exists() && videoFile.lastModified() != loadedVideoTime) {
                initMediaPlayer(videoFile)
            }
        }

        private fun loadPhotoTexture(file: File) {
            try {
                val source = ImageDecoder.createSource(file)
                val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val maxDim = 2048
                    val w = info.size.width
                    val h = info.size.height
                    if (w > maxDim || h > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(w, h)
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
                photoW = bmp.width.coerceAtLeast(1)
                photoH = bmp.height.coerceAtLeast(1)

                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, photoTexId)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                bmp.recycle()

                hasPhotoLoaded = true
                loadedPhotoTime = file.lastModified()
            } catch (_: Exception) {
                hasPhotoLoaded = false
            }
        }

        private fun initMediaPlayer(file: File) {
            releaseMediaPlayer()
            try {
                val st = SurfaceTexture(videoTexId)
                st.setOnFrameAvailableListener({
                    try {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                        hasVideoFrame = true
                        if (showVideo && isEngineVisible) {
                            renderCurrent()
                        }
                    } catch (_: Exception) {}
                }, glHandler)

                val surface = Surface(st)
                surfaceTexture = st
                videoSurface = surface

                val mp = MediaPlayer().apply {
                    setSurface(surface)
                    setVolume(0f, 0f)
                    isLooping = false
                    setDataSource(file.absolutePath)

                    setOnVideoSizeChangedListener { _, w, h ->
                        if (w > 0 && h > 0) {
                            videoW = w
                            videoH = h
                            if (showVideo) renderCurrent()
                        }
                    }

                    setOnPreparedListener { player ->
                        isVideoPrepared = true
                        hasPlayedThisSession = false
                        player.seekTo(0)
                        if (showVideo && isEngineVisible) {
                            player.start()
                        }
                    }

                    setOnCompletionListener {
                        // Para no último frame sem limpar a textura
                        hasPlayedThisSession = true
                    }

                    prepareAsync()
                }

                mediaPlayer = mp
                loadedVideoTime = file.lastModified()
            } catch (_: Exception) {
                releaseMediaPlayer()
            }
        }

        private fun releaseMediaPlayer() {
            isVideoPrepared = false
            hasVideoFrame = false
            loadedVideoTime = 0L
            try {
                mediaPlayer?.reset()
                mediaPlayer?.release()
            } catch (_: Exception) {}
            mediaPlayer = null

            try { videoSurface?.release() } catch (_: Exception) {}
            videoSurface = null

            try { surfaceTexture?.release() } catch (_: Exception) {}
            surfaceTexture = null
        }

        // --- OpenGL ES 2.0 ---

        private fun initGL(holder: SurfaceHolder) {
            releaseGL()

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
            val config = configs[0] ?: return

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, config, holder.surface, intArrayOf(EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

            val verts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            vertexBuf = ByteBuffer.allocateDirect(verts.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(verts).apply { position(0) }
            texBuf = ByteBuffer.allocateDirect(uvs.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().put(uvs).apply { position(0) }

            photoProgram = buildProgram(VERTEX_SHADER, FRAG_PHOTO_SHADER)
            videoProgram = buildProgram(VERTEX_SHADER, FRAG_VIDEO_SHADER)

            val texIds = IntArray(2)
            GLES20.glGenTextures(2, texIds, 0)
            photoTexId = texIds[0]
            videoTexId = texIds[1]

            setupTexParams(GLES20.GL_TEXTURE_2D, photoTexId)
            setupTexParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId)
        }

        private fun setupTexParams(target: Int, texId: Int) {
            GLES20.glBindTexture(target, texId)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun renderCurrent() {
            if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return

            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            if (showVideo && hasVideoFrame) {
                drawQuad(videoProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId, stMatrix, videoW, videoH)
            } else if (hasPhotoLoaded) {
                drawQuad(photoProgram, GLES20.GL_TEXTURE_2D, photoTexId, photoMatrix, photoW, photoH)
            }

            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        private fun drawQuad(
            program: Int,
            target: Int,
            texId: Int,
            texMatrix: FloatArray,
            mediaW: Int,
            mediaH: Int
        ) {
            GLES20.glUseProgram(program)

            val screenRatio = screenW.toFloat() / screenH.toFloat()
            val mediaRatio = mediaW.toFloat() / mediaH.toFloat()
            val scaleX: Float
            val scaleY: Float
            if (mediaRatio > screenRatio) {
                scaleX = mediaRatio / screenRatio
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = screenRatio / mediaRatio
            }

            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
            val uScale = GLES20.glGetUniformLocation(program, "uScale")
            val uMat = GLES20.glGetUniformLocation(program, "uTexMatrix")

            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)

            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf)

            GLES20.glUniform2f(uScale, scaleX, scaleY)
            GLES20.glUniformMatrix4fv(uMat, 1, false, texMatrix, 0)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(target, texId)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPos)
            GLES20.glDisableVertexAttribArray(aTex)
        }

        private fun buildProgram(vSrc: String, fSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc)
            return GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, vs)
                GLES20.glAttachShader(it, fs)
                GLES20.glLinkProgram(it)
            }
        }

        private fun compileShader(type: Int, src: String): Int {
            return GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src)
                GLES20.glCompileShader(it)
            }
        }

        private fun releaseGL() {
            hasPhotoLoaded = false
            loadedPhotoTime = 0L
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec4 aTexCoord;
            uniform vec2 uScale;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPos.xy * uScale, 0.0, 1.0);
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAG_PHOTO_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTexCoord);
            }
        """

        private const val FRAG_VIDEO_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTexCoord);
            }
        """
    }
}
