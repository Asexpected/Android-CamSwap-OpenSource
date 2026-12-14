package io.github.zensu357.camswap;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.zensu357.camswap.utils.LogUtil;

/**
 * OpenGL ES 旋转与双源切换渲染器。
 * 在 MediaPlayer 输出、真实相机 SurfaceTexture 输出与目标 Surface 之间插入 GL 渲染层，
 * 支持 GPU 加速的实时画面旋转，以及无需重启相机的真/假相机实时无缝切换。
 */
public class GLVideoRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "GLVideoRenderer";

    // EGL
    private EGLDisplay mEGLDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext mEGLContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface mEGLSurface = EGL14.EGL_NO_SURFACE;

    // GL
    private int mProgram;
    private int mTextureId;
    private int mCameraTextureId;
    private int maPositionHandle;
    private int maTextureHandle;
    private int muSTMatrixHandle;
    private int muRotMatrixHandle;
    private int muAmbientColorHandle;
    private int muAmbientIntensityHandle;

    // Input/Output
    private SurfaceTexture mInputSurfaceTexture;
    private Surface mInputSurface;
    private SurfaceTexture mCameraSurfaceTexture; // owned by Camera2SessionHook, never released here
    private Surface mTargetSurface; // keep reference for validity checks

    // Matrices
    private final float[] mSTMatrix = new float[16];
    private final float[] mCameraSTMatrix = new float[16];
    private final float[] mRotMatrix = new float[16];

    // State
    private volatile int mRotationDegrees = 0;
    private volatile boolean mUseOriginalCamera = false;
    private volatile boolean mCameraTextureAttached = false;
    private volatile boolean mHasVideoFrame = false;
    private volatile boolean mHasCameraFrame = false;
    private volatile boolean mReleased = false;
    private boolean mInitialized = false;
    private volatile int mSurfaceWidth = 0;
    private volatile int mSurfaceHeight = 0;
    private long mFrameCount = 0;

    // Thread
    private HandlerThread mGLThread;
    private Handler mGLHandler;

    // Tag for logging
    private final String mTag;

    // Geometry buffers
    private FloatBuffer mVertexBuffer;
    private FloatBuffer mTexCoordBuffer;

    // Reusable capture buffer (avoid per-frame allocation)
    private ByteBuffer mCaptureBuffer;
    private int mCaptureBufferSize;

    public GLVideoRenderer(Surface targetSurface, String tag) {
        this(targetSurface, tag, null);
    }

    /**
     * 创建 GL 旋转与双源切换渲染器。
     *
     * @param targetSurface        渲染目标 Surface（应用预览 Surface）
     * @param tag                  日志标识
     * @param cameraSurfaceTexture 可选的真实相机输入 SurfaceTexture（用于 Camera2 实时真/假切换）
     */
    public GLVideoRenderer(Surface targetSurface, String tag, SurfaceTexture cameraSurfaceTexture) {
        mTag = tag;
        mTargetSurface = targetSurface;
        mCameraSurfaceTexture = cameraSurfaceTexture;
        Matrix.setIdentityM(mRotMatrix, 0);
        Matrix.setIdentityM(mSTMatrix, 0);
        Matrix.setIdentityM(mCameraSTMatrix, 0);

        mGLThread = new HandlerThread("GLRenderer-" + tag);
        mGLThread.start();
        mGLHandler = new Handler(mGLThread.getLooper());

        CountDownLatch latch = new CountDownLatch(1);
        mGLHandler.post(() -> {
            try {
                initEGL(targetSurface);
                initGL();
                mInitialized = true;
                LogUtil.log("【CS】【GL】[" + mTag + "] 渲染管线初始化成功！(EGL Surface 尺寸: "
                        + mSurfaceWidth + "x" + mSurfaceHeight
                        + ", InputSurface: " + mInputSurface
                        + ", 真实相机直通=" + mCameraTextureAttached + ")");
            } catch (Exception e) {
                LogUtil.e("【CS】【GL】【致命错误】[" + mTag + "] 初始化失败: " + e.getMessage(), e);
                mInitialized = false;
            }
            latch.countDown();
        });

        try {
            if (!latch.await(3000, TimeUnit.MILLISECONDS)) {
                LogUtil.w("【CS】【GL】【超时】[" + mTag + "] EGL 线程初始化超时 (3000ms)");
            }
        } catch (InterruptedException e) {
            LogUtil.w("【CS】【GL】[" + mTag + "] 初始化被中断: " + e.getMessage());
        }
    }

    public boolean isInitialized() {
        return mInitialized && !mReleased;
    }

    public boolean hasCameraInput() {
        return mCameraTextureAttached && mCameraSurfaceTexture != null;
    }

    /**
     * 获取虚拟视频输入 Surface，供 MediaPlayer.setSurface() 使用。
     */
    public Surface getInputSurface() {
        return mInputSurface;
    }

    public int getSurfaceWidth() {
        return mSurfaceWidth;
    }

    public int getSurfaceHeight() {
        return mSurfaceHeight;
    }

    /**
     * 设置旋转角度（0/90/180/270），实时生效并立即重绘。
     */
    public void setRotation(int degrees) {
        mRotationDegrees = ((degrees % 360) + 360) % 360;
        Handler h = mGLHandler;
        if (mInitialized && !mReleased && h != null) {
            h.post(this::redrawCurrentFrame);
        }
    }

    public int getRotation() {
        return mRotationDegrees;
    }

    /**
     * 实时切换显示真实相机或虚拟视频，无需退出重进相机。
     */
    public void setUseOriginalCamera(boolean useOriginal) {
        mUseOriginalCamera = useOriginal;
        Handler h = mGLHandler;
        if (mInitialized && !mReleased && h != null) {
            h.post(this::redrawCurrentFrame);
        }
    }

    public boolean isUsingOriginalCamera() {
        return mUseOriginalCamera;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (mReleased || !mInitialized)
            return;
        Handler h = mGLHandler;
        if (h != null) {
            h.post(this::drawFrame);
        }
    }

    private void drawFrame() {
        if (mReleased || !mInitialized)
            return;
        if (mTargetSurface != null && !mTargetSurface.isValid()) {
            LogUtil.w("【CS】【GL】[" + mTag + "] 目标 TargetSurface 已失效 (isValid=false)，停止 GPU 渲染");
            mReleased = true;
            return;
        }
        try {
            if (!EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)) {
                return;
            }
            mInputSurfaceTexture.updateTexImage();
            mInputSurfaceTexture.getTransformMatrix(mSTMatrix);
            mHasVideoFrame = true;

            if (mUseOriginalCamera && mCameraTextureAttached) {
                // 真实相机模式下仅消费缓冲，不覆盖屏幕
                return;
            }

            drawTextureToBackBuffer(mTextureId, mSTMatrix, mRotationDegrees, true);
            swapBuffersChecked();
        } catch (Exception e) {
            LogUtil.e("【CS】【GL】[" + mTag + "] drawFrame 渲染发生异常: " + e.getMessage(), e);
        }
    }

    private void drawCameraFrame() {
        if (mReleased || !mInitialized || !mCameraTextureAttached || mCameraSurfaceTexture == null)
            return;
        if (mTargetSurface != null && !mTargetSurface.isValid()) {
            LogUtil.w("【CS】【GL】[" + mTag + "] 目标 TargetSurface 已失效 (isValid=false)，停止相机直通渲染");
            mReleased = true;
            return;
        }
        try {
            if (!EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)) {
                return;
            }
            mCameraSurfaceTexture.updateTexImage();
            mCameraSurfaceTexture.getTransformMatrix(mCameraSTMatrix);
            mHasCameraFrame = true;

            if (!mUseOriginalCamera) {
                // 虚拟视频模式下仅消费真实相机缓冲，保持 Camera HAL 流畅不阻塞
                return;
            }

            drawTextureToBackBuffer(mCameraTextureId, mCameraSTMatrix, 0, false);
            swapBuffersChecked();
        } catch (Exception e) {
            LogUtil.e("【CS】【GL】[" + mTag + "] drawCameraFrame 渲染发生异常: " + e.getMessage(), e);
        }
    }

    private void redrawCurrentFrame() {
        if (mReleased || !mInitialized)
            return;
        if (mTargetSurface != null && !mTargetSurface.isValid()) {
            mReleased = true;
            return;
        }
        try {
            if (!EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)) {
                return;
            }
            if (mUseOriginalCamera && mCameraTextureAttached) {
                if (!mHasCameraFrame) {
                    return;
                }
                drawTextureToBackBuffer(mCameraTextureId, mCameraSTMatrix, 0, false);
                swapBuffersChecked();
            } else {
                if (!mHasVideoFrame) {
                    return;
                }
                drawTextureToBackBuffer(mTextureId, mSTMatrix, mRotationDegrees, true);
                swapBuffersChecked();
            }
        } catch (Exception e) {
            LogUtil.e("【CS】【GL】[" + mTag + "] redrawCurrentFrame 异常: " + e.getMessage(), e);
        }
    }

    private void swapBuffersChecked() {
        mFrameCount++;
        if (mFrameCount == 1) {
            LogUtil.log("【CS】【GL】[" + mTag + "] 接收到第 1 帧纹理并在 GPU 完成绘制上屏！");
        } else if (mFrameCount % 120 == 0) {
            LogUtil.log("【CS】【GLRenderer】持续渲染正常: Tag=" + mTag
                    + " | 尺寸=" + mSurfaceWidth + "x" + mSurfaceHeight
                    + " | 旋转=" + mRotationDegrees + "°"
                    + " | 真实相机=" + mUseOriginalCamera
                    + " | 累计帧=" + mFrameCount);
        }

        if (!EGL14.eglSwapBuffers(mEGLDisplay, mEGLSurface)) {
            int err = EGL14.eglGetError();
            String errExplanation = LogUtil.explainEglError(err);
            LogUtil.e("【CS】【GL】[" + mTag + "] eglSwapBuffers 提交帧缓冲失败: "
                    + errExplanation + " (errCode=" + err + ")", null);
            if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW) {
                mReleased = true;
            }
        }
    }

    /**
     * 将指定外部纹理渲染到后缓冲（不调用 eglSwapBuffers）。
     */
    private void drawTextureToBackBuffer(int textureId, float[] stMatrix, int rotationDegrees, boolean applyAmbient) {
        if (rotationDegrees == 0) {
            Matrix.setIdentityM(mRotMatrix, 0);
        } else {
            Matrix.setRotateM(mRotMatrix, 0, -rotationDegrees, 0, 0, 1.0f);
        }

        // Query surface dimensions for viewport
        int[] width = new int[1];
        int[] height = new int[1];
        EGL14.eglQuerySurface(mEGLDisplay, mEGLSurface, EGL14.EGL_WIDTH, width, 0);
        EGL14.eglQuerySurface(mEGLDisplay, mEGLSurface, EGL14.EGL_HEIGHT, height, 0);
        if (width[0] > 0) {
            mSurfaceWidth = width[0];
        }
        if (height[0] > 0) {
            mSurfaceHeight = height[0];
        }

        if (width[0] > 0 && height[0] > 0) {
            GLES20.glViewport(0, 0, width[0], height[0]);
        }

        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(mProgram);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

        GLES20.glUniformMatrix4fv(muSTMatrixHandle, 1, false, stMatrix, 0);
        GLES20.glUniformMatrix4fv(muRotMatrixHandle, 1, false, mRotMatrix, 0);

        if (applyAmbient) {
            float[] ambientColor = io.github.zensu357.camswap.utils.ScreenColorDetector.INSTANCE.getAmbientColor();
            float ambientIntensity = io.github.zensu357.camswap.utils.ScreenColorDetector.INSTANCE.getAmbientIntensity();
            if (muAmbientColorHandle >= 0) {
                GLES20.glUniform3f(muAmbientColorHandle, ambientColor[0], ambientColor[1], ambientColor[2]);
            }
            if (muAmbientIntensityHandle >= 0) {
                GLES20.glUniform1f(muAmbientIntensityHandle, ambientIntensity);
            }
        } else {
            if (muAmbientColorHandle >= 0) {
                GLES20.glUniform3f(muAmbientColorHandle, 0.0f, 0.0f, 0.0f);
            }
            if (muAmbientIntensityHandle >= 0) {
                GLES20.glUniform1f(muAmbientIntensityHandle, 0.0f);
            }
        }

        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(maPositionHandle);
        GLES20.glVertexAttribPointer(maPositionHandle, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);

        mTexCoordBuffer.position(0);
        GLES20.glEnableVertexAttribArray(maTextureHandle);
        GLES20.glVertexAttribPointer(maTextureHandle, 2, GLES20.GL_FLOAT, false, 0, mTexCoordBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    /**
     * 截取当前渲染帧为 Bitmap（使用渲染器当前旋转角度）。
     */
    public Bitmap captureFrame(int width, int height) {
        return captureFrameWithRotation(width, height, -1);
    }

    /**
     * 截取当前虚拟视频帧并应用指定旋转角度（不影响预览 Surface）。
     *
     * @param rotationDegrees 要应用的旋转角度，-1 表示使用渲染器当前旋转
     */
    public Bitmap captureFrameWithRotation(int width, int height, int rotationDegrees) {
        if (!isInitialized() || mReleased)
            return null;
        final Bitmap[] result = { null };
        CountDownLatch latch = new CountDownLatch(1);
        Handler h = mGLHandler;
        if (h == null) {
            return null;
        }
        h.post(() -> {
            try {
                if (!EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)) {
                    latch.countDown();
                    return;
                }
                try {
                    mInputSurfaceTexture.updateTexImage();
                    mInputSurfaceTexture.getTransformMatrix(mSTMatrix);
                    mHasVideoFrame = true;
                } catch (Throwable ignored) {
                }

                int activeRotation = rotationDegrees >= 0
                        ? ((rotationDegrees % 360) + 360) % 360
                        : mRotationDegrees;

                // 渲染到后缓冲（不 swap，不影响预览显示）
                drawTextureToBackBuffer(mTextureId, mSTMatrix, activeRotation, true);

                int bufSize = width * height * 4;
                if (mCaptureBuffer == null || mCaptureBufferSize != bufSize) {
                    mCaptureBuffer = ByteBuffer.allocateDirect(bufSize);
                    mCaptureBuffer.order(ByteOrder.nativeOrder());
                    mCaptureBufferSize = bufSize;
                }
                mCaptureBuffer.clear();
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, mCaptureBuffer);
                mCaptureBuffer.rewind();

                Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                bmp.copyPixelsFromBuffer(mCaptureBuffer);

                // glReadPixels 输出的图像是上下颠倒的, 翻转
                android.graphics.Matrix matrix = new android.graphics.Matrix();
                matrix.postScale(1, -1);
                result[0] = Bitmap.createBitmap(bmp, 0, 0, width, height, matrix, true);

                bmp.recycle();
            } catch (Exception e) {
                LogUtil.log("【CS】【GL】captureFrame 失败: " + e);
            }
            latch.countDown();
        });
        try {
            latch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return result[0];
    }

    private void initEGL(Surface targetSurface) {
        mEGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (mEGLDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("eglGetDisplay failed");
        }

        int[] version = new int[2];
        if (!EGL14.eglInitialize(mEGLDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
        };

        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(mEGLDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)) {
            throw new RuntimeException("eglChooseConfig failed");
        }
        if (numConfigs[0] == 0) {
            throw new RuntimeException("No matching EGL config");
        }

        int[] contextAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        mEGLContext = EGL14.eglCreateContext(mEGLDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (mEGLContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] surfaceAttribs = { EGL14.EGL_NONE };
        mEGLSurface = EGL14.eglCreateWindowSurface(mEGLDisplay, configs[0], targetSurface, surfaceAttribs, 0);
        if (mEGLSurface == EGL14.EGL_NO_SURFACE) {
            int eglError = EGL14.eglGetError();
            throw new RuntimeException("eglCreateWindowSurface failed with error: " + eglError);
        }

        if (!EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        int[] width = new int[1];
        int[] height = new int[1];
        EGL14.eglQuerySurface(mEGLDisplay, mEGLSurface, EGL14.EGL_WIDTH, width, 0);
        EGL14.eglQuerySurface(mEGLDisplay, mEGLSurface, EGL14.EGL_HEIGHT, height, 0);
        mSurfaceWidth = width[0];
        mSurfaceHeight = height[0];
        LogUtil.log("【CS】【GL】EGL Surface dimensions initialized: " + width[0] + "x" + height[0]);

        if (width[0] <= 1 && height[0] <= 1) {
            throw new RuntimeException(
                    "EGL Surface too small (" + width[0] + "x" + height[0] + "), skipping GL renderer");
        }
    }

    private void initGL() {
        int vertexShader = GLHelper.loadShader(GLES20.GL_VERTEX_SHADER, GLHelper.VERTEX_SHADER);
        int fragmentShader = GLHelper.loadShader(GLES20.GL_FRAGMENT_SHADER, GLHelper.FRAGMENT_SHADER);
        mProgram = GLES20.glCreateProgram();
        GLES20.glAttachShader(mProgram, vertexShader);
        GLES20.glAttachShader(mProgram, fragmentShader);
        GLES20.glLinkProgram(mProgram);

        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(mProgram, GLES20.GL_LINK_STATUS, linkStatus, 0);
        if (linkStatus[0] != GLES20.GL_TRUE) {
            String error = GLES20.glGetProgramInfoLog(mProgram);
            GLES20.glDeleteProgram(mProgram);
            throw new RuntimeException("Program link failed: " + error);
        }

        maPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
        maTextureHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoord");
        muSTMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uSTMatrix");
        muRotMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uRotMatrix");
        muAmbientColorHandle = GLES20.glGetUniformLocation(mProgram, "uAmbientColor");
        muAmbientIntensityHandle = GLES20.glGetUniformLocation(mProgram, "uAmbientIntensity");

        // Create two external OES textures: [0]=virtual video, [1]=real camera passthrough
        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        mTextureId = textures[0];
        mCameraTextureId = textures[1];

        for (int texId : textures) {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        // Create input SurfaceTexture bound to the virtual video external texture
        mInputSurfaceTexture = new SurfaceTexture(mTextureId);
        mInputSurfaceTexture.setOnFrameAvailableListener(this, mGLHandler);
        mInputSurface = new Surface(mInputSurfaceTexture);

        // Attach optional real camera SurfaceTexture for zero-restart live switching
        if (mCameraSurfaceTexture != null) {
            try {
                try {
                    mCameraSurfaceTexture.attachToGLContext(mCameraTextureId);
                } catch (RuntimeException firstAttempt) {
                    try {
                        mCameraSurfaceTexture.detachFromGLContext();
                    } catch (Throwable ignored) {
                    }
                    mCameraSurfaceTexture.attachToGLContext(mCameraTextureId);
                }
                mCameraSurfaceTexture.setOnFrameAvailableListener(st -> {
                    if (!mReleased && mInitialized) {
                        Handler h = mGLHandler;
                        if (h != null) {
                            h.post(this::drawCameraFrame);
                        }
                    }
                }, mGLHandler);
                mCameraTextureAttached = true;
            } catch (Throwable t) {
                mCameraTextureAttached = false;
                LogUtil.w("【CS】【GL】[" + mTag + "] 绑定真实相机纹理失败，仅使用虚拟视频输出: " + t.getMessage());
            }
        }

        mVertexBuffer = GLHelper.createFloatBuffer(GLHelper.VERTICES);
        mTexCoordBuffer = GLHelper.createFloatBuffer(GLHelper.TEX_COORDS);
    }

    /**
     * 释放所有 GL/EGL 资源。调用后该渲染器不可再使用。
     */
    public void release() {
        if (mReleased)
            return;
        mReleased = true;
        CountDownLatch releaseLatch = new CountDownLatch(1);
        Handler h = mGLHandler;
        if (h != null) {
            h.post(() -> {
                try {
                    releaseInternal();
                } finally {
                    releaseLatch.countDown();
                }
            });
        } else {
            releaseLatch.countDown();
        }

        try {
            releaseLatch.await(1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        if (mGLThread != null) {
            mGLThread.quitSafely();
            try {
                mGLThread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        mGLHandler = null;
        mGLThread = null;
    }

    private void releaseInternal() {
        if (mCameraSurfaceTexture != null && mCameraTextureAttached) {
            try {
                mCameraSurfaceTexture.setOnFrameAvailableListener(null);
            } catch (Throwable ignored) {
            }
            try {
                if (mEGLDisplay != EGL14.EGL_NO_DISPLAY && mEGLSurface != EGL14.EGL_NO_SURFACE
                        && mEGLContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(mEGLDisplay, mEGLSurface, mEGLSurface, mEGLContext);
                }
                mCameraSurfaceTexture.detachFromGLContext();
            } catch (Throwable ignored) {
            }
            mCameraTextureAttached = false;
        }
        mCameraSurfaceTexture = null;

        if (mInputSurface != null) {
            mInputSurface.release();
            mInputSurface = null;
        }
        if (mInputSurfaceTexture != null) {
            mInputSurfaceTexture.release();
            mInputSurfaceTexture = null;
        }
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
        if (mTextureId != 0) {
            GLES20.glDeleteTextures(1, new int[] { mTextureId }, 0);
            mTextureId = 0;
        }
        if (mCameraTextureId != 0) {
            GLES20.glDeleteTextures(1, new int[] { mCameraTextureId }, 0);
            mCameraTextureId = 0;
        }
        if (mEGLSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(mEGLDisplay, mEGLSurface);
            mEGLSurface = EGL14.EGL_NO_SURFACE;
        }
        if (mEGLContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(mEGLDisplay, mEGLContext);
            mEGLContext = EGL14.EGL_NO_CONTEXT;
        }
        if (mEGLDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(mEGLDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglTerminate(mEGLDisplay);
            mEGLDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    // ---- Static helpers for managing multiple renderers ----

    public static GLVideoRenderer createSafely(Surface targetSurface, String tag) {
        return createSafely(targetSurface, tag, null);
    }

    /**
     * 安全创建渲染器（可选绑定真实相机 SurfaceTexture），失败时返回 null 而非抛异常。
     */
    public static GLVideoRenderer createSafely(Surface targetSurface, String tag,
            SurfaceTexture cameraSurfaceTexture) {
        if (targetSurface == null || !targetSurface.isValid()) {
            LogUtil.log("【CS】【GL】" + tag + " 目标 Surface 无效，跳过创建");
            return null;
        }
        try {
            GLVideoRenderer renderer = new GLVideoRenderer(targetSurface, tag, cameraSurfaceTexture);
            if (renderer.isInitialized()) {
                return renderer;
            } else {
                renderer.release();
                LogUtil.log("【CS】【GL】" + tag + " 初始化失败，回退到直接播放");
                return null;
            }
        } catch (Exception e) {
            LogUtil.log("【CS】【GL】" + tag + " 创建异常: " + e);
            return null;
        }
    }

    /**
     * 安全释放渲染器。
     */
    public static void releaseSafely(GLVideoRenderer renderer) {
        if (renderer != null) {
            try {
                renderer.release();
            } catch (Exception e) {
                LogUtil.log("【CS】【GL】释放渲染器异常: " + e);
            }
        }
    }
}
