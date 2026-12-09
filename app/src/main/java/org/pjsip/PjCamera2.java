/*
 * Copyright (C) 2021 Teluu Inc. (http://www.teluu.com)
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */
package org.pjsip;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.SurfaceHolder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.pjsip.PjCameraInfo2;

public class PjCamera2
{
    private final String TAG = "PjCamera2";
    private static final long SLATE_INTERVAL_MS = 66L;
    private static volatile boolean cameraPaused = false;
    private static final Set<PjCamera2> activeInstances = new HashSet<>();

    private final Object stateLock = new Object();
    private CameraDevice camera = null;
    private CameraCaptureSession previewSession = null;

    private boolean isRunning = false;
    private boolean start_with_fps = true;
    private int camIdx;
    private final long userData;
    private final int fps;
    private final int w;
    private final int h;
    private final int fmt;

    private ImageReader imageReader;
    private HandlerThread handlerThread = null;
    private Handler handler;
    private ByteBuffer slateBuffer = null;
    private ByteBuffer slatePlane0 = null;
    private ByteBuffer slatePlane1 = null;
    private ByteBuffer slatePlane2 = null;
    private int slateOrient = -1;

    /* For debugging purpose only */
    private final SurfaceView surfaceView;

    public static void SetCameraPaused(boolean paused) {
        cameraPaused = paused;
        List<PjCamera2> snapshot;
        synchronized (activeInstances) {
            snapshot = new ArrayList<>(activeInstances);
        }
        for (PjCamera2 inst : snapshot) {
            inst.updatePauseState(paused);
        }
    }

    public static boolean IsCameraPaused() {
        return cameraPaused;
    }

    native void PushFrame2(long userData_,
                           ByteBuffer plane0, int rowStride0, int pixStride0,
                           ByteBuffer plane1, int rowStride1, int pixStride1,
                           ByteBuffer plane2, int rowStride2, int pixStride2);

    private final Runnable slateTick = new Runnable() {
        @Override
        public void run() {
            Handler hLocal;
            synchronized (stateLock) {
                if (!isRunning || !cameraPaused || handler == null) {
                    return;
                }
                hLocal = handler;
            }
            if (slatePlane0 != null) {
                PushFrame2(userData, slatePlane0, w, 1, slatePlane1, w / 2, 1, slatePlane2, w / 2, 1);
            }
            synchronized (stateLock) {
                if (isRunning && cameraPaused && handler == hLocal) {
                    hLocal.postDelayed(this, SLATE_INTERVAL_MS);
                }
            }
        }
    };

    ImageReader.OnImageAvailableListener imageAvailListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = null;
            try {
                if (!isRunning || cameraPaused)
                    return;

                image = reader.acquireLatestImage();
                if (image == null)
                    return;

                /* Get planes buffers. According to the docs, the buffers are always direct buffers */
                Image.Plane[] planes = image.getPlanes();
                ByteBuffer plane0 = planes[0].getBuffer();
                ByteBuffer plane1 = planes.length > 1 ? planes[1].getBuffer() : null;
                ByteBuffer plane2 = planes.length > 2 ? planes[2].getBuffer() : null;
                assert plane0.isDirect();

                PushFrame2( userData,
                            plane0, planes[0].getRowStride(), planes[0].getPixelStride(),
                            plane1, plane1!=null? planes[1].getRowStride():0, plane1!=null? planes[1].getPixelStride():0,
                            plane2, plane2!=null? planes[2].getRowStride():0, plane2!=null? planes[2].getPixelStride():0);
            } catch (Exception ignored) {
            } finally {
                if (image != null) {
                    image.close();
                }
            }
        }
    };

    private final CameraDevice.StateCallback camStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice c) {
            Log.i(TAG, "CameraDevice.StateCallback.onOpened");
            synchronized (stateLock) {
                if (!isRunning || cameraPaused) {
                    c.close();
                    return;
                }
                camera = c;
            }
            StartPreview();
        }
        @Override
        public void onClosed(CameraDevice c) {
            Log.i(TAG, "CameraDevice.StateCallback.onClosed");
        }
        @Override
        public void onDisconnected(CameraDevice c) {
            Log.i(TAG, "CameraDevice.StateCallback.onDisconnected");
            Stop();
        }
        @Override
        public void onError(CameraDevice c, int error) {
            Log.e(TAG, "CameraDevice.StateCallback.onError: " + error);

            boolean was_with_fps = start_with_fps;
            Stop();

            /* First retry */
            if ((error == CameraDevice.StateCallback.ERROR_CAMERA_DEVICE ||
                 error == CameraDevice.StateCallback.ERROR_CAMERA_SERVICE) &&
                was_with_fps)
            {
                Log.i(TAG, "Retrying without enforcing frame rate..");
                start_with_fps = false;
                Start();
            }
        }
    };

    private final SurfaceHolder.Callback surfaceHolderCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            Log.d(TAG, "SurfaceHolder.Callback.surfaceCreated");
            if (camera != null) {
                StartPreview();
            }
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder,
                                   int format, int width, int height)
        {
            Log.d(TAG, "SurfaceHolder.Callback.surfaceChanged");
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder)
        {
            Log.d(TAG, "SurfaceHolder.Callback.surfaceDestroyed");
        }
    };

    public PjCamera2(int idx, int w_, int h_, int fmt_, int fps_,
                    long userData_, SurfaceView surface)
    {
        camIdx = idx;
        w = w_;
        h = h_;
        fmt = fmt_;
        userData = userData_;
        fps = fps_;
        surfaceView = surface;
    }

    public int SwitchDevice(int idx)
    {
        boolean isCaptureRunning = isRunning;
        int oldIdx = camIdx;

        if (isCaptureRunning)
            Stop();

        camIdx = idx;

        if (isCaptureRunning) {
            int ret = Start();
            if (ret != 0) {
                /* Try to revert back */
                camIdx = oldIdx;
                Start();
                return ret;
            }
        }

        return 0;
    }

    private void StartPreview()
    {
        try {
            List<Surface> surfaceList = new ArrayList<>();
            surfaceList.add(imageReader.getSurface());
            if (surfaceView != null)
                surfaceList.add(surfaceView.getHolder().getSurface());

            camera.createCaptureSession(surfaceList,
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession session) {
                        Log.d(TAG, "CameraCaptureSession.StateCallback.onConfigured");

                        try {
                            CaptureRequest.Builder previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                            previewBuilder.addTarget(imageReader.getSurface());
                            if (surfaceView != null)
                                previewBuilder.addTarget(surfaceView.getHolder().getSurface());
                            previewBuilder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                            if (start_with_fps) {
                                Range<Integer> fpsRange = new Range<>(fps, fps);
                                previewBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                            }
                            session.setRepeatingRequest(previewBuilder.build(), null, handler);
                            previewSession = session;
                        } catch (Exception e) {
                            Log.d(TAG, e.getMessage());
                            Stop();
                        }
                        if (surfaceView!=null)
                            surfaceView.getHolder().addCallback(surfaceHolderCallback);
                    }
                    @Override
                    public void onConfigureFailed(CameraCaptureSession session) {
                        Log.e(TAG, "CameraCaptureSession.StateCallback.onConfigureFailed");
                        Stop();
                    }
                }, handler);
        } catch (Exception e) {
            Log.d(TAG, e.getMessage());
            Stop();
        }
    }

    private void ensureSlateBuffers(int sensorOrient) {
        if (slateBuffer != null && slateOrient == sensorOrient) {
            return;
        }
        int preRotate = (360 - ((sensorOrient % 360 + 360) % 360)) % 360;
        boolean swap = (preRotate % 180) != 0;
        int portraitW = swap ? h : w;
        int portraitH = swap ? w : h;

        Bitmap portraitBmp = Bitmap.createBitmap(portraitW, portraitH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(portraitBmp);
        canvas.drawColor(Color.rgb(18, 22, 31));

        float cx = portraitW * 0.5f;
        float cy = portraitH * 0.45f;
        float minSide = Math.min(portraitW, portraitH);
        float badgeR = minSide * 0.16f;

        Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        badgePaint.setColor(Color.rgb(30, 38, 52));
        canvas.drawCircle(cx, cy, badgeR, badgePaint);

        Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(2f, minSide * 0.005f));
        borderPaint.setColor(Color.rgb(58, 70, 92));
        canvas.drawCircle(cx, cy, badgeR, borderPaint);

        Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        iconPaint.setColor(Color.WHITE);
        float bodyW = badgeR * 0.72f;
        float bodyH = badgeR * 0.50f;
        float bodyLeft = cx - bodyW * 0.62f;
        float bodyTop = cy - bodyH * 0.5f;
        float cornerR = bodyH * 0.22f;
        canvas.drawRoundRect(new RectF(bodyLeft, bodyTop, bodyLeft + bodyW, bodyTop + bodyH), cornerR, cornerR, iconPaint);

        android.graphics.Path lens = new android.graphics.Path();
        float lensLeft = bodyLeft + bodyW + badgeR * 0.06f;
        float lensRight = lensLeft + badgeR * 0.28f;
        lens.moveTo(lensLeft, cy - bodyH * 0.24f);
        lens.lineTo(lensRight, cy - bodyH * 0.44f);
        lens.lineTo(lensRight, cy + bodyH * 0.44f);
        lens.lineTo(lensLeft, cy + bodyH * 0.24f);
        lens.close();
        canvas.drawPath(lens, iconPaint);

        Paint cutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        cutPaint.setColor(Color.rgb(30, 38, 52));
        cutPaint.setStrokeWidth(Math.max(5f, badgeR * 0.20f));
        cutPaint.setStrokeCap(Paint.Cap.ROUND);
        float slashR = badgeR * 0.58f;
        canvas.drawLine(cx - slashR, cy - slashR, cx + slashR, cy + slashR, cutPaint);

        Paint slashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        slashPaint.setColor(Color.rgb(241, 245, 249));
        slashPaint.setStrokeWidth(Math.max(3f, badgeR * 0.11f));
        slashPaint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLine(cx - slashR, cy - slashR, cx + slashR, cy + slashR, slashPaint);

        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.rgb(203, 213, 225));
        textPaint.setTextSize(minSide * 0.055f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("Camera off", cx, cy + badgeR + minSide * 0.10f, textPaint);

        Bitmap targetBmp;
        if (preRotate != 0) {
            Matrix matrix = new Matrix();
            matrix.postRotate(preRotate);
            Bitmap rotated = Bitmap.createBitmap(portraitBmp, 0, 0, portraitW, portraitH, matrix, true);
            portraitBmp.recycle();
            targetBmp = Bitmap.createScaledBitmap(rotated, w, h, true);
            if (targetBmp != rotated) {
                rotated.recycle();
            }
        } else {
            targetBmp = portraitBmp;
        }

        int[] pixels = new int[w * h];
        targetBmp.getPixels(pixels, 0, w, 0, 0, w, h);
        targetBmp.recycle();

        int ySize = w * h;
        int uvW = w / 2;
        int uvH = h / 2;
        int uvSize = uvW * uvH;
        ByteBuffer buf = ByteBuffer.allocateDirect(ySize + uvSize * 2);

        for (int row = 0; row < h; row++) {
            int rowBase = row * w;
            for (int col = 0; col < w; col++) {
                int argb = pixels[rowBase + col];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                buf.put(rowBase + col, (byte) (y < 0 ? 0 : (y > 255 ? 255 : y)));
            }
        }
        for (int row = 0; row < uvH; row++) {
            int r2 = row * 2;
            for (int col = 0; col < uvW; col++) {
                int c2 = col * 2;
                int argb = pixels[r2 * w + c2];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                int uvIdx = row * uvW + col;
                buf.put(ySize + uvIdx, (byte) (u < 0 ? 0 : (u > 255 ? 255 : u)));
                buf.put(ySize + uvSize + uvIdx, (byte) (v < 0 ? 0 : (v > 255 ? 255 : v)));
            }
        }

        buf.position(0);
        buf.limit(ySize);
        slatePlane0 = buf.slice();

        buf.position(ySize);
        buf.limit(ySize + uvSize);
        slatePlane1 = buf.slice();

        buf.position(ySize + uvSize);
        buf.limit(ySize + uvSize * 2);
        slatePlane2 = buf.slice();

        buf.clear();
        slateBuffer = buf;
        slateOrient = sensorOrient;
    }

    private void closeHardwareCameraLocked() {
        if (previewSession != null) {
            try { previewSession.close(); } catch (Exception ignored) {}
            previewSession = null;
        }
        if (camera != null) {
            try { camera.close(); } catch (Exception ignored) {}
            camera = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) {}
            imageReader = null;
        }
    }

    private int openHardwareCameraLocked() {
        PjCameraInfo2 ci = PjCameraInfo2.GetCameraInfo(camIdx);
        if (ci == null) {
            Log.e(TAG, "Invalid device index: " + camIdx);
            return -1;
        }
        CameraManager cm = PjCameraInfo2.GetCameraManager();
        if (cm == null)
            return -2;

        imageReader = ImageReader.newInstance(w, h, fmt, 3);
        imageReader.setOnImageAvailableListener(imageAvailListener, handler);
        try {
            cm.openCamera(ci.id, camStateCallback, handler);
            return 0;
        } catch (SecurityException se) {
            Log.w(TAG, "Camera permission not granted: " + se.getMessage());
            closeHardwareCameraLocked();
            return -10;
        } catch (Exception e) {
            Log.d(TAG, String.valueOf(e.getMessage()));
            closeHardwareCameraLocked();
            return -10;
        }
    }

    private void startSlateStreamLocked() {
        PjCameraInfo2 ci = PjCameraInfo2.GetCameraInfo(camIdx);
        int orient = (ci != null) ? ci.orient : 270;
        ensureSlateBuffers(orient);
        if (handler != null) {
            handler.removeCallbacks(slateTick);
            handler.post(slateTick);
        }
    }

    private void updatePauseState(boolean paused) {
        synchronized (stateLock) {
            if (!isRunning) {
                return;
            }
            if (paused) {
                closeHardwareCameraLocked();
                startSlateStreamLocked();
                Log.i(TAG, "Camera paused: streaming Camera-off slate (" + w + "x" + h + ")");
            } else {
                if (handler != null) {
                    handler.removeCallbacks(slateTick);
                }
                if (camera == null) {
                    openHardwareCameraLocked();
                }
                Log.i(TAG, "Camera resumed: reopening Camera2 (" + w + "x" + h + ")");
            }
        }
    }

    public int Start()
    {
        PjCameraInfo2 ci = PjCameraInfo2.GetCameraInfo(camIdx);
        if (ci == null) {
            Log.e(TAG, "Invalid device index: " + camIdx);
            return -1;
        }

        CameraManager cm = PjCameraInfo2.GetCameraManager();
        if (cm == null)
            return -2;

        synchronized (activeInstances) {
            activeInstances.add(this);
        }

        synchronized (stateLock) {
            handlerThread = new HandlerThread("Cam2HandlerThread");
            handlerThread.start();
            handler = new Handler(handlerThread.getLooper());
            isRunning = true;

            if (cameraPaused) {
                startSlateStreamLocked();
                Log.i(TAG, "Started in Camera-off slate mode (" + w + "x" + h + ")");
                return 0;
            }
            int rc = openHardwareCameraLocked();
            if (rc == 0) {
                return 0;
            }
        }
        Stop();
        return -10;
    }

    public void Stop()
    {
        synchronized (activeInstances) {
            activeInstances.remove(this);
        }

        HandlerThread threadToJoin;
        synchronized (stateLock) {
            if (!isRunning)
                return;

            isRunning = false;
            Log.d(TAG, "Stopping..");

            if (handler != null) {
                handler.removeCallbacks(slateTick);
            }
            closeHardwareCameraLocked();

            if (surfaceView != null)
                surfaceView.getHolder().removeCallback(surfaceHolderCallback);

            threadToJoin = handlerThread;
            handlerThread = null;
            handler = null;
        }

        if (threadToJoin != null) {
            threadToJoin.quitSafely();
            try {
                if (threadToJoin.getId() != Thread.currentThread().getId()) {
                    Log.d(TAG, "Wait thread..");
                    threadToJoin.join();
                    Log.d(TAG, "Wait thread done");
                }
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }

        /* Reset setting */
        start_with_fps = true;

        Log.d(TAG, "Stopped.");
    }

}
