package com.mqltv;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Ultra-lightweight OpenGL ES 2.0 video surface for ExoPlayer that performs hardware-accelerated
 * GPU deinterlacing on {@code GL_TEXTURE_EXTERNAL_OES} frames without frame drops.
 *
 * <p>Key optimizations for legacy STBs (Huawei EC6108V9 / Mali-450 MP / Android 4.4):
 * <ul>
 *   <li>Uses an {@link AtomicInteger} frame counter instead of a boolean flag so synchronous
 *       {@code MediaCodec -> BufferQueue} frames are never stranded in {@code omxvdec} when
 *       multiple frames arrive within a single VSync interval.</li>
 *   <li>Exploits hardware {@code GL_LINEAR} bilinear filtering at {@code +/- 0.5} scanline
 *       offsets ({@code vTcTop}, {@code vTcBot}) computed in {@code highp} vertex stage:
 *       convolving two {@code [0.5, 0.5]} bilinear taps spaced 1 scanline apart yields the exact
 *       {@code [0.25, 0.50, 0.25]} deinterlace comb filter in just <b>2 texture reads and 1
 *       multiply-add</b> on the Mali-450 fragment core.</li>
 * </ul>
 */
public final class DeinterlaceGlVideoView extends GLSurfaceView {

    private static final String TAG = "DeinterlaceGL";

    public interface SurfaceListener {
        void onVideoSurfaceReady(@Nullable Surface surface);
    }

    private final VideoRenderer renderer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    @Nullable private SurfaceListener surfaceListener;
    private volatile boolean glPaused = false;
    @Nullable private Surface lastDispatchedSurface = null;

    public DeinterlaceGlVideoView(Context context) {
        this(context, null);
    }

    public DeinterlaceGlVideoView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        setEGLContextClientVersion(2);
        if (Build.VERSION.SDK_INT <= 17) {
            // Android 4.2 (API 17) GLSurfaceView defaults to 16-bit RGB_565 (5-6-5) without dithering,
            // which causes severe green/magenta rainbow contour banding on skin tones and gradients.
            setEGLConfigChooser(8, 8, 8, 8, 0, 0);
            getHolder().setFormat(PixelFormat.RGBA_8888);
        } else {
            // Android 4.3+ SimpleEGLConfigChooser(false) selects 24/32-bit RGBX_8888 (HWC_BLENDING_NONE).
            setEGLConfigChooser(false);
        }
        setPreserveEGLContextOnPause(true);

        renderer = new VideoRenderer(this);
        setRenderer(renderer);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    public void setSurfaceListener(@Nullable SurfaceListener listener) {
        this.surfaceListener = listener;
        this.lastDispatchedSurface = null;
        if (!glPaused) {
            Surface current = renderer.getVideoSurface();
            if (listener != null && current != null && current.isValid()) {
                this.lastDispatchedSurface = current;
                listener.onVideoSurfaceReady(current);
            }
        }
    }

    @Nullable
    public Surface getVideoSurface() {
        if (glPaused) return null;
        return renderer.getVideoSurface();
    }

    @Override
    public void onPause() {
        glPaused = true;
        lastDispatchedSurface = null;
        super.onPause();
    }

    @Override
    public void onResume() {
        glPaused = false;
        super.onResume();
        queueEvent(() -> {
            Surface current = renderer.getVideoSurface();
            if (current != null && current.isValid()) {
                dispatchSurfaceReady(current);
            }
        });
    }

    /**
     * @param adaptiveMode {@code true} for 3-tap comb-adaptive mode;
     *                     {@code false} (default) for ultra-fast 2-tap hardware-bilinear [1,2,1]/4 blend.
     */
    public void setAdaptiveMode(boolean adaptiveMode) {
        renderer.setAdaptiveMode(adaptiveMode);
        requestRender();
    }

    public void setVideoGeometry(int videoWidth, int videoHeight, float pixelWidthHeightRatio) {
        renderer.updateVideoGeometry(getContext(), videoWidth, videoHeight, pixelWidthHeightRatio);
        requestRender();
    }

    public void refreshDisplayMode() {
        renderer.refreshDisplayMode(getContext());
        requestRender();
    }

    public void releaseSurfaceResources() {
        lastDispatchedSurface = null;
        renderer.releaseSurface();
    }

    private void dispatchSurfaceReady(@Nullable final Surface surface) {
        mainHandler.post(() -> {
            if (!glPaused && surfaceListener != null && surface != null && surface.isValid()) {
                if (surface != lastDispatchedSurface) {
                    lastDispatchedSurface = surface;
                    surfaceListener.onVideoSurfaceReady(surface);
                }
            }
        });
    }

    private static final class VideoRenderer implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

        // Fast 2-tap shader: +/- 0.5 scanline offset + hardware GL_LINEAR = exact [1, 2, 1]/4 filter!
        private static final String VERTEX_SHADER_FAST =
                "uniform highp mat4 uTexMatrix;\n" +
                "uniform highp vec2 uScale;\n" +
                "uniform highp float uHalfInvVideoHeight;\n" +
                "attribute highp vec4 aPosition;\n" +
                "attribute highp vec2 aTexCoord;\n" +
                "varying highp vec2 vTcTop;\n" +
                "varying highp vec2 vTcBot;\n" +
                "void main() {\n" +
                "    gl_Position = vec4(aPosition.x * uScale.x, aPosition.y * uScale.y, 0.0, 1.0);\n" +
                "    highp vec2 tc = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n" +
                "    highp vec2 halfStepY = (uTexMatrix * vec4(0.0, uHalfInvVideoHeight, 0.0, 0.0)).xy;\n" +
                "    vTcTop = tc - halfStepY;\n" +
                "    vTcBot = tc + halfStepY;\n" +
                "}\n";

        private static final String FRAGMENT_SHADER_FAST =
                "#extension GL_OES_EGL_image_external : require\n" +
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
                "precision highp float;\n" +
                "#else\n" +
                "precision mediump float;\n" +
                "#endif\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "varying vec2 vTcTop;\n" +
                "varying vec2 vTcBot;\n" +
                "void main() {\n" +
                "    vec4 a = texture2D(sTexture, vTcTop);\n" +
                "    vec4 b = texture2D(sTexture, vTcBot);\n" +
                "    gl_FragColor = vec4((a.rgb + b.rgb) * 0.5, 1.0);\n" +
                "}\n";

        // Optional 3-tap spatial comb-adaptive shader
        private static final String VERTEX_SHADER_ADAPTIVE =
                "uniform highp mat4 uTexMatrix;\n" +
                "uniform highp vec2 uScale;\n" +
                "uniform highp float uInvVideoHeight;\n" +
                "attribute highp vec4 aPosition;\n" +
                "attribute highp vec2 aTexCoord;\n" +
                "varying highp vec2 vTcCenter;\n" +
                "varying highp vec2 vTcPrev;\n" +
                "varying highp vec2 vTcNext;\n" +
                "void main() {\n" +
                "    gl_Position = vec4(aPosition.x * uScale.x, aPosition.y * uScale.y, 0.0, 1.0);\n" +
                "    highp vec2 tc = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n" +
                "    highp vec2 stepY = (uTexMatrix * vec4(0.0, uInvVideoHeight, 0.0, 0.0)).xy;\n" +
                "    vTcCenter = tc;\n" +
                "    vTcPrev = tc - stepY;\n" +
                "    vTcNext = tc + stepY;\n" +
                "}\n";

        private static final String FRAGMENT_SHADER_ADAPTIVE =
                "#extension GL_OES_EGL_image_external : require\n" +
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
                "precision highp float;\n" +
                "#else\n" +
                "precision mediump float;\n" +
                "#endif\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "varying vec2 vTcCenter;\n" +
                "varying vec2 vTcPrev;\n" +
                "varying vec2 vTcNext;\n" +
                "void main() {\n" +
                "    vec3 c = texture2D(sTexture, vTcCenter).rgb;\n" +
                "    vec3 p = texture2D(sTexture, vTcPrev).rgb;\n" +
                "    vec3 n = texture2D(sTexture, vTcNext).rgb;\n" +
                "    vec3 avgOpp = (p + n) * 0.5;\n" +
                "    vec3 lumaW = vec3(0.299, 0.587, 0.114);\n" +
                "    float combScore = dot(abs(c - avgOpp), lumaW) - 0.5 * dot(abs(p - n), lumaW);\n" +
                "    float w = smoothstep(0.004, 0.022, combScore);\n" +
                "    gl_FragColor = vec4(mix(c, (c + avgOpp) * 0.5, w), 1.0);\n" +
                "}\n";

        private static final float[] QUAD_VERTICES = {
                -1.0f, -1.0f, 0.0f, 0.0f,
                 1.0f, -1.0f, 1.0f, 0.0f,
                -1.0f,  1.0f, 0.0f, 1.0f,
                 1.0f,  1.0f, 1.0f, 1.0f,
        };

        private final DeinterlaceGlVideoView parentView;
        private final FloatBuffer vertexBuffer;
        private final float[] texMatrix = new float[16];
        private final AtomicInteger pendingFrames = new AtomicInteger(0);

        // Fast 2-tap program handles
        private int fastProg = 0;
        private int fastPosLoc = -1;
        private int fastTcLoc = -1;
        private int fastMatrixLoc = -1;
        private int fastScaleLoc = -1;
        private int fastHalfInvHLoc = -1;

        // Adaptive 3-tap program handles
        private int adaptProg = 0;
        private int adaptPosLoc = -1;
        private int adaptTcLoc = -1;
        private int adaptMatrixLoc = -1;
        private int adaptScaleLoc = -1;
        private int adaptInvHLoc = -1;

        private int oesTexId = 0;
        private boolean priorityBoosted = false;

        @Nullable private volatile SurfaceTexture surfaceTexture;
        @Nullable private volatile Surface videoSurface;
        private boolean hasValidFrame = false;

        private volatile int viewportWidth = 1280;
        private volatile int viewportHeight = 720;
        private volatile int videoWidth = 0;
        private volatile int videoHeight = 1080;
        private volatile float pixelRatio = 1.0f;
        private volatile float scaleX = 1.0f;
        private volatile float scaleY = 1.0f;
        private volatile boolean adaptiveMode = false;

        VideoRenderer(DeinterlaceGlVideoView parentView) {
            this.parentView = parentView;
            Matrix.setIdentityM(texMatrix, 0);
            vertexBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES.length * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            vertexBuffer.put(QUAD_VERTICES).position(0);
        }

        @Nullable
        Surface getVideoSurface() {
            return videoSurface;
        }

        void setAdaptiveMode(boolean adaptive) {
            this.adaptiveMode = adaptive;
        }

        void updateVideoGeometry(Context context, int w, int h, float par) {
            if (w > 0 && h > 0) {
                this.videoWidth = w;
                this.videoHeight = h;
                this.pixelRatio = par > 0f ? par : 1.0f;
            }
            recomputeScale(context);
        }

        void refreshDisplayMode(Context context) {
            recomputeScale(context);
        }

        private void recomputeScale(@Nullable Context context) {
            if (context == null) return;
            int vw = viewportWidth;
            int vh = viewportHeight;
            if (vw <= 0 || vh <= 0) {
                scaleX = 1.0f;
                scaleY = 1.0f;
                return;
            }

            int vidW = videoWidth;
            int vidH = videoHeight;
            float par = pixelRatio;

            int effective = VideoDisplayHelper.getEffectiveDisplayMode(context, vidW, vidH, par);
            boolean sdAutoZoom = VideoDisplayHelper.isMedia3SdAutoZoom(context, vidW, vidH, par);

            if (effective == PlaybackPrefs.VIDEO_DISPLAY_FILL || (effective == PlaybackPrefs.VIDEO_DISPLAY_ZOOM && sdAutoZoom)) {
                scaleX = 1.0f;
                scaleY = 1.0f;
                return;
            }

            float forced = VideoDisplayHelper.forcedAspectRatio(effective);
            float targetAr = forced > 0f ? forced : VideoDisplayHelper.displayAspect(vidW, vidH, par);
            if (targetAr <= 0f) {
                scaleX = 1.0f;
                scaleY = 1.0f;
                return;
            }

            float screenAr = (float) vw / (float) vh;
            if (effective == PlaybackPrefs.VIDEO_DISPLAY_ZOOM) {
                if (targetAr > screenAr) {
                    scaleX = targetAr / screenAr;
                    scaleY = 1.0f;
                } else {
                    scaleX = 1.0f;
                    scaleY = screenAr / targetAr;
                }
            } else {
                if (targetAr > screenAr) {
                    scaleX = 1.0f;
                    scaleY = screenAr / targetAr;
                } else {
                    scaleX = targetAr / screenAr;
                    scaleY = 1.0f;
                }
            }
        }

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            if (!priorityBoosted) {
                priorityBoosted = true;
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
                } catch (Throwable ignored) {}
            }

            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0f, 0f, 0f, 1f);

            fastProg = createProgram(VERTEX_SHADER_FAST, FRAGMENT_SHADER_FAST);
            if (fastProg != 0) {
                fastPosLoc = GLES20.glGetAttribLocation(fastProg, "aPosition");
                fastTcLoc = GLES20.glGetAttribLocation(fastProg, "aTexCoord");
                fastMatrixLoc = GLES20.glGetUniformLocation(fastProg, "uTexMatrix");
                fastScaleLoc = GLES20.glGetUniformLocation(fastProg, "uScale");
                fastHalfInvHLoc = GLES20.glGetUniformLocation(fastProg, "uHalfInvVideoHeight");
            }

            adaptProg = createProgram(VERTEX_SHADER_ADAPTIVE, FRAGMENT_SHADER_ADAPTIVE);
            if (adaptProg != 0) {
                adaptPosLoc = GLES20.glGetAttribLocation(adaptProg, "aPosition");
                adaptTcLoc = GLES20.glGetAttribLocation(adaptProg, "aTexCoord");
                adaptMatrixLoc = GLES20.glGetUniformLocation(adaptProg, "uTexMatrix");
                adaptScaleLoc = GLES20.glGetUniformLocation(adaptProg, "uScale");
                adaptInvHLoc = GLES20.glGetUniformLocation(adaptProg, "uInvVideoHeight");
            }

            releaseSurface();

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            oesTexId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            hasValidFrame = false;
            pendingFrames.set(0);

            SurfaceTexture st = new SurfaceTexture(oesTexId);
            st.setOnFrameAvailableListener(this);
            Surface s = new Surface(st);

            surfaceTexture = st;
            videoSurface = s;
            parentView.dispatchSurfaceReady(s);
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int width, int height) {
            viewportWidth = width > 0 ? width : 1280;
            viewportHeight = height > 0 ? height : 720;
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight);
            recomputeScale(parentView.getContext());
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            SurfaceTexture st = surfaceTexture;
            int queued = pendingFrames.get();
            if (queued > 0 && st != null) {
                // Consume 1 frame per VSync so bursts of 2 frames render smoothly across consecutive
                // VSyncs via requestRender(); only skip ahead if >=3 frames back up so omxvdec never stalls.
                int consumeCount = queued > 2 ? (queued - 1) : 1;
                for (int i = 0; i < consumeCount; i++) {
                    if (pendingFrames.decrementAndGet() < 0) {
                        pendingFrames.set(0);
                        break;
                    }
                    try {
                        st.updateTexImage();
                        hasValidFrame = true;
                    } catch (Throwable t) {
                        Log.w(TAG, "updateTexImage failed", t);
                        break;
                    }
                }
                if (hasValidFrame) {
                    st.getTransformMatrix(texMatrix);
                }
                if (pendingFrames.get() > 0) {
                    parentView.requestRender();
                }
            }

            float sx = scaleX;
            float sy = scaleY;
            if (!hasValidFrame || oesTexId == 0) {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                return;
            }
            if (sx < 0.999f || sy < 0.999f) {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);

            int h = videoHeight > 0 ? videoHeight : 1080;
            boolean useAdapt = adaptiveMode && adaptProg != 0;

            if (useAdapt) {
                GLES20.glUseProgram(adaptProg);
                GLES20.glUniformMatrix4fv(adaptMatrixLoc, 1, false, texMatrix, 0);
                GLES20.glUniform2f(adaptScaleLoc, sx, sy);
                GLES20.glUniform1f(adaptInvHLoc, 1.0f / (float) h);

                vertexBuffer.position(0);
                GLES20.glEnableVertexAttribArray(adaptPosLoc);
                GLES20.glVertexAttribPointer(adaptPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

                vertexBuffer.position(2);
                GLES20.glEnableVertexAttribArray(adaptTcLoc);
                GLES20.glVertexAttribPointer(adaptTcLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);
            } else {
                if (fastProg == 0) return;
                GLES20.glUseProgram(fastProg);
                GLES20.glUniformMatrix4fv(fastMatrixLoc, 1, false, texMatrix, 0);
                GLES20.glUniform2f(fastScaleLoc, sx, sy);
                GLES20.glUniform1f(fastHalfInvHLoc, 0.5f / (float) h);

                vertexBuffer.position(0);
                GLES20.glEnableVertexAttribArray(fastPosLoc);
                GLES20.glVertexAttribPointer(fastPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

                vertexBuffer.position(2);
                GLES20.glEnableVertexAttribArray(fastTcLoc);
                GLES20.glVertexAttribPointer(fastTcLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);
            }

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        @Override
        public void onFrameAvailable(SurfaceTexture st) {
            pendingFrames.incrementAndGet();
            parentView.requestRender();
        }

        synchronized void releaseSurface() {
            hasValidFrame = false;
            pendingFrames.set(0);
            Surface s = videoSurface;
            videoSurface = null;
            if (s != null) {
                try { s.release(); } catch (Throwable ignored) {}
            }
            SurfaceTexture st = surfaceTexture;
            surfaceTexture = null;
            if (st != null) {
                try { st.setOnFrameAvailableListener(null); } catch (Throwable ignored) {}
                try { st.release(); } catch (Throwable ignored) {}
            }
        }

        private static int loadShader(int type, String source) {
            int shader = GLES20.glCreateShader(type);
            if (shader == 0) return 0;
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] compiled = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
            if (compiled[0] == 0) {
                Log.e(TAG, "Shader compile error (" + type + "): " + GLES20.glGetShaderInfoLog(shader));
                GLES20.glDeleteShader(shader);
                return 0;
            }
            return shader;
        }

        private static int createProgram(String vertexSource, String fragmentSource) {
            int vs = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource);
            if (vs == 0) return 0;
            int fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
            if (fs == 0) {
                GLES20.glDeleteShader(vs);
                return 0;
            }
            int program = GLES20.glCreateProgram();
            if (program == 0) return 0;
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);
            int[] linkStatus = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0);
            if (linkStatus[0] != GLES20.GL_TRUE) {
                Log.e(TAG, "Program link error: " + GLES20.glGetProgramInfoLog(program));
                GLES20.glDeleteProgram(program);
                return 0;
            }
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return program;
        }
    }
}
