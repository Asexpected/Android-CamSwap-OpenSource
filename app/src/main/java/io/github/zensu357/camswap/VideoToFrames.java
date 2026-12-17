package io.github.zensu357.camswap;

import android.annotation.SuppressLint;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;

import io.github.zensu357.camswap.utils.LogUtil;

public class VideoToFrames implements Runnable {
    private static final String TAG = "VideoToFrames";
    private static final long DEFAULT_TIMEOUT_US = 10000;

    private static final int COLOR_FormatI420 = 1;
    private static final int COLOR_FormatNV21 = 2;

    private final int decodeColorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;

    private LinkedBlockingQueue<byte[]> mQueue;
    private OutputImageFormat outputImageFormat;
    private volatile boolean stopDecode = false;
    private int mVideoRotation = 0;

    private String videoFilePath;
    private FileDescriptor videoFd;
    private ParcelFileDescriptor videoPfd;
    private Throwable throwable;
    private Thread childThread;
    private Surface play_surf;

    private int targetWidth = 0;
    private int targetHeight = 0;

    // 复用缩放查找表，避免每帧重复计算与分配
    private int cachedSrcW = -1;
    private int cachedSrcH = -1;
    private int cachedDstW = -1;
    private int cachedDstH = -1;
    private int cachedCropX = 0;
    private int cachedCropY = 0;
    private int cachedScaleY_fp = 0;
    private int[] cachedXMap;
    private int[] cachedUvXMap;

    private Callback callback;

    public interface Callback {
        void onFinishDecode();

        void onDecodeFrame(int index);
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    public void setEnqueue(LinkedBlockingQueue<byte[]> queue) {
        mQueue = queue;
    }

    // 设置输出位置，没啥用
    public void setSaveFrames(String dir, OutputImageFormat imageFormat) throws IOException {
        outputImageFormat = imageFormat;
    }

    public void set_surfcae(Surface player_surface) {
        if (player_surface != null) {
            play_surf = player_surface;
        }
    }

    public void stopDecode() {
        stopDecode = true;
        Thread t = childThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            childThread = null;
        }
    }

    public void reset(String videoFilePath) throws Throwable {
        stopDecode();
        stopDecode = false;
        this.throwable = null;
        this.videoFd = null;
        this.videoPfd = null;
        this.videoFilePath = videoFilePath;
        childThread = null;
        if (videoFilePath != null && !videoFilePath.isEmpty()) {
            decode(videoFilePath);
        }
    }

    public void reset(ParcelFileDescriptor pfd) throws Throwable {
        stopDecode();
        stopDecode = false;
        this.throwable = null;
        this.videoFilePath = null;
        this.videoPfd = pfd;
        this.videoFd = (pfd != null) ? pfd.getFileDescriptor() : null;
        childThread = null;
        if (pfd != null) {
            decode(pfd);
        }
    }

    public void decode(String videoFilePath) throws Throwable {
        this.videoFilePath = videoFilePath;
        if (childThread == null) {
            childThread = new Thread(this, "decode");
            childThread.start();
            if (throwable != null) {
                throw throwable;
            }
        }
    }

    public void decode(ParcelFileDescriptor pfd) throws Throwable {
        if (pfd == null) {
            return;
        }
        this.videoPfd = pfd;
        this.videoFd = pfd.getFileDescriptor();
        if (childThread == null) {
            childThread = new Thread(this, "decode");
            childThread.start();
            if (throwable != null) {
                throw throwable;
            }
        }
    }

    public void decode(FileDescriptor fd) throws Throwable {
        this.videoFd = fd;
        if (childThread == null) {
            childThread = new Thread(this, "decode");
            childThread.start();
            if (throwable != null) {
                throw throwable;
            }
        }
    }

    public void run() {
        final ParcelFileDescriptor localPfd = this.videoPfd;
        final FileDescriptor localFd = this.videoFd;
        final String localPath = this.videoFilePath;
        try {
            if (localFd != null) {
                videoDecode(localFd, localPfd);
            } else if (localPath != null && !localPath.isEmpty()) {
                videoDecode(localPath);
            } else {
                LogUtil.log("【CS】【decoder】视频源为空，跳过解码");
            }
        } catch (Throwable t) {
            throwable = t;
        }
    }

    @SuppressLint("WrongConstant")
    public void videoDecode(FileDescriptor fd) throws IOException {
        videoDecode(fd, this.videoPfd);
    }

    @SuppressLint("WrongConstant")
    private void videoDecode(FileDescriptor fd, ParcelFileDescriptor pfdToClose) throws IOException {
        LogUtil.log("【CS】【decoder】开始解码(FD)");
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(fd);
            String rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (rotation != null) {
                mVideoRotation = Integer.parseInt(rotation);
                LogUtil.log("【CS】【decoder】视频旋转角度: " + mVideoRotation);
            }
        } catch (Exception e) {
            LogUtil.log("【CS】【decoder】获取视频旋转角度失败: " + e.getMessage());
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(fd);
            int trackIndex = selectTrack(extractor);
            if (trackIndex < 0) {
                LogUtil.log("【CS】【decoder】未发现视频轨道(FD)");
                return;
            }
            extractor.selectTrack(trackIndex);
            MediaFormat mediaFormat = extractor.getTrackFormat(trackIndex);
            String mime = mediaFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            showSupportedColorFormat(decoder.getCodecInfo().getCapabilitiesForType(mime));
            if (isColorFormatSupported(decodeColorFormat, decoder.getCodecInfo().getCapabilitiesForType(mime))) {
                mediaFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, decodeColorFormat);
                LogUtil.log("【CS】【decoder】设置解码颜色格式为 " + decodeColorFormat);
            } else {
                LogUtil.log("【CS】【decoder】无法设置解码颜色格式, 颜色格式类型 " + decodeColorFormat + " 不支持");
            }
            decodeFramesToImage(decoder, extractor, mediaFormat);
            try {
                decoder.stop();
            } catch (IllegalStateException ignored) {
            }
            while (!stopDecode) {
                extractor.seekTo(0, 0);
                decodeFramesToImage(decoder, extractor, mediaFormat);
                try {
                    decoder.stop();
                } catch (IllegalStateException ignored) {
                }
            }
        } catch (Exception e) {
            LogUtil.log("【CS】【decoder】【videoFD】" + e.toString());
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (IllegalStateException ignored) {
                }
                decoder.release();
            }
            if (extractor != null) {
                extractor.release();
            }
            if (pfdToClose != null) {
                try {
                    pfdToClose.close();
                } catch (IOException ignored) {
                }
                if (videoPfd == pfdToClose) {
                    videoPfd = null;
                }
            }
        }
    }

    @SuppressLint("WrongConstant")
    public void videoDecode(String videoFilePath) throws IOException {
        if (videoFilePath == null || videoFilePath.isEmpty()) {
            LogUtil.log("【CS】【decoder】视频路径为空，跳过解码");
            return;
        }
        LogUtil.log("【CS】【decoder】开始解码(" + videoFilePath + ")");
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(videoFilePath);
            String rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (rotation != null) {
                mVideoRotation = Integer.parseInt(rotation);
                LogUtil.log("【CS】【decoder】视频旋转角度: " + mVideoRotation);
            }
        } catch (Exception e) {
            LogUtil.log("【CS】【decoder】获取视频旋转角度失败: " + e.getMessage());
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(videoFilePath);
            int trackIndex = selectTrack(extractor);
            if (trackIndex < 0) {
                LogUtil.log("【CS】【decoder】未发现视频轨道(" + videoFilePath + ")");
                return;
            }
            extractor.selectTrack(trackIndex);
            MediaFormat mediaFormat = extractor.getTrackFormat(trackIndex);
            String mime = mediaFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            showSupportedColorFormat(decoder.getCodecInfo().getCapabilitiesForType(mime));
            if (isColorFormatSupported(decodeColorFormat, decoder.getCodecInfo().getCapabilitiesForType(mime))) {
                mediaFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, decodeColorFormat);
                LogUtil.log("【CS】【decoder】设置解码颜色格式为 " + decodeColorFormat);
            } else {
                LogUtil.log("【CS】【decoder】无法设置解码颜色格式，颜色格式类型 " + decodeColorFormat + " 不支持");
            }
            decodeFramesToImage(decoder, extractor, mediaFormat);
            try {
                decoder.stop();
            } catch (IllegalStateException ignored) {
            }
            while (!stopDecode) {
                extractor.seekTo(0, 0);
                decodeFramesToImage(decoder, extractor, mediaFormat);
                try {
                    decoder.stop();
                } catch (IllegalStateException ignored) {
                }
            }
        } catch (Exception e) {
            LogUtil.log("【CS】【decoder】【videofile】" + e.toString());
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (IllegalStateException ignored) {
                }
                decoder.release();
            }
            if (extractor != null) {
                extractor.release();
            }
        }
    }

    private void showSupportedColorFormat(MediaCodecInfo.CodecCapabilities caps) {
        StringBuilder sb = new StringBuilder("supported color format: ");
        for (int c : caps.colorFormats) {
            sb.append(c).append("\t");
        }
        LogUtil.log("【CS】" + sb.toString());
    }

    private boolean isColorFormatSupported(int colorFormat, MediaCodecInfo.CodecCapabilities caps) {
        for (int c : caps.colorFormats) {
            if (c == colorFormat) {
                return true;
            }
        }
        return false;
    }

    private void decodeFramesToImage(MediaCodec decoder, MediaExtractor extractor, MediaFormat mediaFormat) {
        boolean is_first = false;
        long startWhen = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        int manualOffset = 0;
        try {
            manualOffset = HookMain.getConfig().getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
        } catch (Exception ignored) {
        }
        int initialEffectiveRotation = (mVideoRotation + manualOffset + 360) % 360;
        boolean needSoftDecode = (initialEffectiveRotation != 0) || outputImageFormat != null;

        Surface configSurface = needSoftDecode ? null : play_surf;
        decoder.configure(mediaFormat, configSurface, null, 0);

        boolean sawInputEOS = false;
        boolean sawOutputEOS = false;
        decoder.start();
        final int width = mediaFormat.getInteger(MediaFormat.KEY_WIDTH);
        final int height = mediaFormat.getInteger(MediaFormat.KEY_HEIGHT);
        int outputFrameCount = 0;
        while (!sawOutputEOS && !stopDecode) {
            if (!sawInputEOS) {
                int inputBufferId = decoder.dequeueInputBuffer(DEFAULT_TIMEOUT_US);
                if (inputBufferId >= 0) {
                    ByteBuffer inputBuffer = decoder.getInputBuffer(inputBufferId);
                    int sampleSize = extractor.readSampleData(inputBuffer, 0);
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inputBufferId, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        sawInputEOS = true;
                    } else {
                        long presentationTimeUs = extractor.getSampleTime();
                        decoder.queueInputBuffer(inputBufferId, 0, sampleSize, presentationTimeUs, 0);
                        extractor.advance();
                    }
                }
            }
            int outputBufferId = decoder.dequeueOutputBuffer(info, DEFAULT_TIMEOUT_US);
            if (outputBufferId >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    sawOutputEOS = true;
                }
                boolean doRender = (info.size != 0);
                if (doRender && !stopDecode) {
                    outputFrameCount++;
                    if (callback != null) {
                        callback.onDecodeFrame(outputFrameCount);
                    }
                    if (!is_first) {
                        startWhen = System.currentTimeMillis();
                        is_first = true;
                    }
                    if (configSurface == null) {
                        Image image = decoder.getOutputImage(outputBufferId);
                        if (image != null) {
                            try {
                                int currentManualOffset = 0;
                                try {
                                    currentManualOffset = HookMain.getConfig()
                                            .getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
                                } catch (Exception ignored) {
                                }
                                int effectiveRotation = (mVideoRotation + currentManualOffset + 360) % 360;

                                boolean needSwapDimensions = (effectiveRotation == 90 || effectiveRotation == 270);
                                int finalWidth = needSwapDimensions ? height : width;
                                int finalHeight = needSwapDimensions ? width : height;

                                byte[] rawData = getDataFromImage(image, COLOR_FormatNV21);
                                byte[] processedData = rawData;

                                // 1. Rotation（及时把中间缓冲归还 BytePool）
                                if (effectiveRotation != 0) {
                                    byte[] rotated = rotateNV21(processedData, width, height, effectiveRotation);
                                    if (rotated != processedData) {
                                        BytePool.release(processedData);
                                        processedData = rotated;
                                    }
                                }

                                // 2. Scaling（及时把上一步缓冲归还 BytePool）
                                if (targetWidth > 0 && targetHeight > 0
                                        && (finalWidth != targetWidth || finalHeight != targetHeight)) {
                                    byte[] scaled = cropAndScaleNV21(processedData, finalWidth, finalHeight,
                                            targetWidth, targetHeight);
                                    if (scaled != processedData) {
                                        BytePool.release(processedData);
                                        processedData = scaled;
                                    }
                                    finalWidth = targetWidth;
                                    finalHeight = targetHeight;
                                }

                                boolean retained = false;
                                if (mQueue != null) {
                                    try {
                                        mQueue.put(processedData);
                                        retained = true;
                                    } catch (InterruptedException e) {
                                        if (!stopDecode) {
                                            LogUtil.log("【CS】" + e.toString());
                                        }
                                    }
                                }
                                if (outputImageFormat != null) {
                                    byte[] old = HookMain.data_buffer;
                                    HookMain.data_buffer = processedData;
                                    retained = true;
                                    Camera1Handler.notifyPreviewFrameBufferReady();
                                    if (targetWidth == 0 || targetHeight == 0) {
                                        HookMain.mwidth = finalWidth;
                                        HookMain.mhight = finalHeight;
                                    }
                                    if (old != null && old.length > 1 && old != processedData) {
                                        BytePool.release(old);
                                    }
                                }

                                if (play_surf != null) {
                                    try {
                                        renderNV21ToSurface(processedData, finalWidth, finalHeight, play_surf);
                                    } catch (Exception e) {
                                        LogUtil.log("【CS】渲染到Surface失败: " + e.toString());
                                    }
                                }

                                if (!retained) {
                                    BytePool.release(processedData);
                                }
                            } finally {
                                image.close();
                            }
                        }
                    }
                    long sleepTime = info.presentationTimeUs / 1000 - (System.currentTimeMillis() - startWhen);
                    if (sleepTime > 0 && !stopDecode) {
                        try {
                            Thread.sleep(sleepTime);
                        } catch (InterruptedException e) {
                            if (!stopDecode) {
                                LogUtil.log("【CS】" + e.toString());
                                LogUtil.log("【CS】线程延迟出错");
                            }
                        }
                    }
                }
                decoder.releaseOutputBuffer(outputBufferId, doRender && !stopDecode && configSurface != null);
            }
        }
        if (callback != null) {
            callback.onFinishDecode();
        }
    }

    public void setTargetSize(int w, int h) {
        this.targetWidth = w;
        this.targetHeight = h;
    }

    private void ensureScaleTables(int srcW, int srcH, int dstW, int dstH) {
        if (cachedSrcW == srcW && cachedSrcH == srcH
                && cachedDstW == dstW && cachedDstH == dstH
                && cachedXMap != null && cachedUvXMap != null) {
            return;
        }
        float srcAspect = (float) srcW / srcH;
        float dstAspect = (float) dstW / dstH;

        int cropW = srcW;
        int cropH = srcH;
        int cropX = 0;
        int cropY = 0;

        if (srcAspect > dstAspect) {
            cropW = ((int) (srcH * dstAspect)) & ~1;
            cropX = ((srcW - cropW) / 2) & ~1;
        } else if (srcAspect < dstAspect) {
            cropH = ((int) (srcW / dstAspect)) & ~1;
            cropY = ((srcH - cropH) / 2) & ~1;
        }
        if (cropW < 2) cropW = Math.min(2, srcW);
        if (cropH < 2) cropH = Math.min(2, srcH);

        int scaleX_fp = (cropW << 16) / dstW;
        int scaleY_fp = (cropH << 16) / dstH;

        int[] xMap = new int[dstW];
        int maxX = srcW - 1;
        for (int x = 0; x < dstW; x++) {
            int sx = cropX + ((x * scaleX_fp) >> 16);
            xMap[x] = sx > maxX ? maxX : sx;
        }

        int dstHalfW = dstW >> 1;
        int maxUvX = Math.max(0, (srcW >> 1) - 1);
        int cropHalfX = cropX >> 1;
        int[] uvXMap = new int[dstHalfW];
        for (int x = 0; x < dstHalfW; x++) {
            int sx = cropHalfX + ((x * scaleX_fp) >> 16);
            if (sx > maxUvX) sx = maxUvX;
            uvXMap[x] = sx << 1;
        }

        cachedSrcW = srcW;
        cachedSrcH = srcH;
        cachedDstW = dstW;
        cachedDstH = dstH;
        cachedCropX = cropX;
        cachedCropY = cropY;
        cachedScaleY_fp = scaleY_fp;
        cachedXMap = xMap;
        cachedUvXMap = uvXMap;
    }

    private byte[] cropAndScaleNV21(byte[] src, int srcW, int srcH, int dstW, int dstH) {
        ensureScaleTables(srcW, srcH, dstW, dstH);

        byte[] dst = BytePool.acquire(dstW * dstH * 3 / 2);
        int[] xMap = cachedXMap;
        int[] uvXMap = cachedUvXMap;
        int cropY = cachedCropY;
        int scaleY_fp = cachedScaleY_fp;

        // Y 平面：纯整数定点数采样
        int maxY = srcH - 1;
        for (int y = 0; y < dstH; y++) {
            int sy = cropY + ((y * scaleY_fp) >> 16);
            if (sy > maxY) sy = maxY;
            int srcRowOffset = sy * srcW;
            int dstRowOffset = y * dstW;
            for (int x = 0; x < dstW; x++) {
                dst[dstRowOffset + x] = src[srcRowOffset + xMap[x]];
            }
        }

        // UV 平面
        int srcUVStart = srcW * srcH;
        int dstUVStart = dstW * dstH;
        int dstHalfW = dstW >> 1;
        int dstHalfH = dstH >> 1;
        int cropHalfY = cropY >> 1;
        int maxUvY = Math.max(0, (srcH >> 1) - 1);

        for (int y = 0; y < dstHalfH; y++) {
            int sy = cropHalfY + ((y * scaleY_fp) >> 16);
            if (sy > maxUvY) sy = maxUvY;
            int srcRowOffset = srcUVStart + sy * srcW;
            int dstRowOffset = dstUVStart + y * dstW;
            for (int x = 0; x < dstHalfW; x++) {
                int srcColOffset = uvXMap[x];
                int dstColOffset = x << 1;
                dst[dstRowOffset + dstColOffset] = src[srcRowOffset + srcColOffset];
                dst[dstRowOffset + dstColOffset + 1] = src[srcRowOffset + srcColOffset + 1];
            }
        }
        return dst;
    }

    /**
     * 将 NV21 数据转为 Bitmap 并渲染到指定 Surface。
     * 用于 Camera2 reader 路径在旋转后手动渲染帧。
     */
    private void renderNV21ToSurface(byte[] nv21Data, int width, int height, Surface surface) {
        android.graphics.YuvImage yuvImage = new android.graphics.YuvImage(
                nv21Data, android.graphics.ImageFormat.NV21, width, height, null);
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        yuvImage.compressToJpeg(new android.graphics.Rect(0, 0, width, height), 90, baos);
        byte[] jpegData = baos.toByteArray();
        android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(jpegData, 0, jpegData.length);

        if (bitmap != null) {
            android.graphics.Canvas canvas = surface.lockCanvas(null);
            if (canvas != null) {
                android.graphics.Rect destRect = new android.graphics.Rect(0, 0, canvas.getWidth(), canvas.getHeight());
                canvas.drawBitmap(bitmap, null, destRect, null);
                surface.unlockCanvasAndPost(canvas);
            }
            bitmap.recycle();
        }
    }

    private byte[] rotateNV21(byte[] input, int width, int height, int rotation) {
        int frameSize = width * height;
        int totalLen = frameSize + (frameSize >> 1);
        if (input == null || input.length < totalLen) {
            return input;
        }
        if (rotation != 90 && rotation != 180 && rotation != 270) {
            return input;
        }

        byte[] output = BytePool.acquire(totalLen);
        int evenWidth = width & ~1;
        int halfHeight = height >> 1;

        // 90 degrees CW
        if (rotation == 90) {
            int k = 0;
            for (int x = 0; x < width; x++) {
                for (int y = height - 1; y >= 0; y--) {
                    output[k++] = input[y * width + x];
                }
            }
            for (int x = 0; x < evenWidth; x += 2) {
                for (int y = halfHeight - 1; y >= 0; y--) {
                    int idx = frameSize + y * width + x;
                    output[k++] = input[idx];
                    output[k++] = input[idx + 1];
                }
            }
            return output;
        }

        // 180 degrees
        if (rotation == 180) {
            int k = 0;
            for (int i = frameSize - 1; i >= 0; i--) {
                output[k++] = input[i];
            }
            for (int i = totalLen - 2; i >= frameSize; i -= 2) {
                output[k++] = input[i];
                output[k++] = input[i + 1];
            }
            return output;
        }

        // 270 degrees CW (or 90 CCW)
        int k = 0;
        for (int x = width - 1; x >= 0; x--) {
            for (int y = 0; y < height; y++) {
                output[k++] = input[y * width + x];
            }
        }
        for (int x = evenWidth - 2; x >= 0; x -= 2) {
            for (int y = 0; y < halfHeight; y++) {
                int idx = frameSize + y * width + x;
                output[k++] = input[idx];
                output[k++] = input[idx + 1];
            }
        }
        return output;
    }

    private static int selectTrack(MediaExtractor extractor) {
        int numTracks = extractor.getTrackCount();
        for (int i = 0; i < numTracks; i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isImageFormatSupported(Image image) {
        int format = image.getFormat();
        switch (format) {
            case ImageFormat.YUV_420_888:
            case ImageFormat.NV21:
            case ImageFormat.YV12:
                return true;
        }
        return false;
    }

    private static byte[] getDataFromImage(Image image, int colorFormat) {
        if (colorFormat != COLOR_FormatI420 && colorFormat != COLOR_FormatNV21) {
            throw new IllegalArgumentException("only support COLOR_FormatI420 and COLOR_FormatNV21");
        }
        if (!isImageFormatSupported(image)) {
            throw new RuntimeException("can't convert Image to byte array, format " + image.getFormat());
        }
        Rect crop = image.getCropRect();
        int format = image.getFormat();
        int width = crop.width();
        int height = crop.height();
        Image.Plane[] planes = image.getPlanes();
        byte[] data = BytePool.acquire(width * height * ImageFormat.getBitsPerPixel(format) / 8);
        byte[] rowData = new byte[planes[0].getRowStride()];
        int channelOffset = 0;
        int outputStride = 1;
        for (int i = 0; i < planes.length; i++) {
            switch (i) {
                case 0:
                    channelOffset = 0;
                    outputStride = 1;
                    break;
                case 1:
                    if (colorFormat == COLOR_FormatI420) {
                        channelOffset = width * height;
                        outputStride = 1;
                    } else if (colorFormat == COLOR_FormatNV21) {
                        channelOffset = width * height + 1;
                        outputStride = 2;
                    }
                    break;
                case 2:
                    if (colorFormat == COLOR_FormatI420) {
                        channelOffset = (int) (width * height * 1.25);
                        outputStride = 1;
                    } else if (colorFormat == COLOR_FormatNV21) {
                        channelOffset = width * height;
                        outputStride = 2;
                    }
                    break;
            }
            ByteBuffer buffer = planes[i].getBuffer();
            int rowStride = planes[i].getRowStride();
            int pixelStride = planes[i].getPixelStride();
            int shift = (i == 0) ? 0 : 1;
            int w = width >> shift;
            int h = height >> shift;
            buffer.position(rowStride * (crop.top >> shift) + pixelStride * (crop.left >> shift));
            for (int row = 0; row < h; row++) {
                int length;
                if (pixelStride == 1 && outputStride == 1) {
                    length = w;
                    buffer.get(data, channelOffset, length);
                    channelOffset += length;
                } else {
                    length = (w - 1) * pixelStride + 1;
                    buffer.get(rowData, 0, length);
                    for (int col = 0; col < w; col++) {
                        data[channelOffset] = rowData[col * pixelStride];
                        channelOffset += outputStride;
                    }
                }
                if (row < h - 1) {
                    buffer.position(buffer.position() + rowStride - length);
                }
            }
        }
        return data;
    }
}

enum OutputImageFormat {
    I420("I420"),
    NV21("NV21"),
    JPEG("JPEG");

    private final String friendlyName;

    OutputImageFormat(String friendlyName) {
        this.friendlyName = friendlyName;
    }

    public String toString() {
        return friendlyName;
    }
}