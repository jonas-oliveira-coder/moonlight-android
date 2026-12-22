package com.limelight.nvstream;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;

import android.view.Surface;
import android.view.WindowManager;

import com.limelight.LimeLog;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streams JPEG camera frames from the Android device to Sunshine's virtual camera receiver.
 */
public class CameraStreamClient {
    private static final int CAMERA_PORT = 48017;
    private static final int FRAME_MAGIC = 0x4D43414D; // "MCAM"

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final LinkedBlockingQueue<byte[]> frameQueue = new LinkedBlockingQueue<>(2);

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private Thread networkThread;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private Socket socket;
    private Context appContext;
    private int sensorOrientation = 0;
    private boolean isFrontCamera = false;
    private Range<Integer> targetFpsRange = null;

    public boolean isRunning() {
        return running.get();
    }

    public void start(final Context context, final String host, final String facingOption) {
        start(context, host, facingOption, "auto");
    }

    public void start(final Context context, final String host, final String facingOption, final String qualityOption) {
        if (context == null || host == null || host.isEmpty() || facingOption == null || "none".equals(facingOption)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            LimeLog.warning("CameraStreamClient: CAMERA permission not granted");
            return;
        }
        if (running.getAndSet(true)) {
            return;
        }

        final int targetFacing = "front".equals(facingOption)
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        this.appContext = context.getApplicationContext();
        this.isFrontCamera = (targetFacing == CameraCharacteristics.LENS_FACING_FRONT);

        cameraThread = new HandlerThread("MoonlightCamera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        networkThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runNetworkLoop(host);
            }
        }, "CameraStreamNet");
        networkThread.start();

        openCamera(context, targetFacing, qualityOption != null ? qualityOption : "auto");
    }

    private void openCamera(Context context, int targetFacing, String qualityOption) {
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            stop();
            return;
        }

        try {
            String chosenId = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == targetFacing) {
                    chosenId = id;
                    break;
                }
            }
            if (chosenId == null && manager.getCameraIdList().length > 0) {
                chosenId = manager.getCameraIdList()[0];
            }
            if (chosenId == null) {
                LimeLog.warning("CameraStreamClient: no camera available");
                stop();
                return;
            }

            CameraCharacteristics chosenChars = manager.getCameraCharacteristics(chosenId);
            Integer orientation = chosenChars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 0;
            Integer actualFacing = chosenChars.get(CameraCharacteristics.LENS_FACING);
            isFrontCamera = actualFacing != null && actualFacing == CameraCharacteristics.LENS_FACING_FRONT;

            final int[] profile = resolveQualityProfile(context, chosenChars, qualityOption);
            final int maxW = profile[0];
            final int maxH = profile[1];
            final long minFrameIntervalMs = profile[2];
            final int jpegQuality = profile[3];
            final int targetFps = profile[4];
            targetFpsRange = findBestFpsRange(chosenChars, targetFps);

            Size chosenSize = chooseBestSize(chosenChars, maxW, maxH);
            LimeLog.info("CameraStreamClient: selected " + chosenSize.getWidth() + "x" + chosenSize.getHeight()
                    + " (quality=" + jpegQuality + ", minInterval=" + minFrameIntervalMs + "ms)");
            imageReader = ImageReader.newInstance(chosenSize.getWidth(), chosenSize.getHeight(), ImageFormat.YUV_420_888, 2);
            imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                private long lastFrameMs = 0;

                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = null;
                    try {
                        image = reader.acquireLatestImage();
                        if (image == null || !running.get()) {
                            return;
                        }
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now - lastFrameMs < minFrameIntervalMs) {
                            return;
                        }
                        lastFrameMs = now;
                        int rotDeg = computeRotationDegrees();
                        byte[] jpeg = yuv420ToJpeg(image, jpegQuality, rotDeg);
                        if (jpeg != null) {
                            while (!frameQueue.offer(jpeg)) {
                                frameQueue.poll();
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (image != null) {
                            image.close();
                        }
                    }
                }
            }, cameraHandler);

            manager.openCamera(chosenId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (!running.get()) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    startPreviewSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    LimeLog.warning("CameraStreamClient: camera error " + error);
                    camera.close();
                    cameraDevice = null;
                    stop();
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException e) {
            LimeLog.warning("CameraStreamClient: failed to open camera: " + e.getMessage());
            stop();
        }
    }

    private void startPreviewSession() {
        if (cameraDevice == null || imageReader == null || !running.get()) {
            return;
        }
        try {
            final CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(imageReader.getSurface());
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            if (targetFpsRange != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange);
            }

            cameraDevice.createCaptureSession(Collections.singletonList(imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (!running.get() || cameraDevice == null) {
                                return;
                            }
                            captureSession = session;
                            try {
                                session.setRepeatingRequest(builder.build(), null, cameraHandler);
                            } catch (CameraAccessException | IllegalStateException e) {
                                LimeLog.warning("CameraStreamClient: repeating request failed: " + e.getMessage());
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            LimeLog.warning("CameraStreamClient: capture session configure failed");
                        }
                    }, cameraHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            LimeLog.warning("CameraStreamClient: failed to start session: " + e.getMessage());
        }
    }

    private int computeRotationDegrees() {
        int deviceDegrees = 0;
        if (appContext != null) {
            WindowManager wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null && wm.getDefaultDisplay() != null) {
                switch (wm.getDefaultDisplay().getRotation()) {
                    case Surface.ROTATION_90:
                        deviceDegrees = 90;
                        break;
                    case Surface.ROTATION_180:
                        deviceDegrees = 180;
                        break;
                    case Surface.ROTATION_270:
                        deviceDegrees = 270;
                        break;
                    default:
                        deviceDegrees = 0;
                        break;
                }
            }
        }
        if (isFrontCamera) {
            return (sensorOrientation + deviceDegrees) % 360;
        }
        return (sensorOrientation - deviceDegrees + 360) % 360;
    }

    private static byte[] rotateNv21(byte[] nv21, int width, int height, int rotationDegrees) {
        if (rotationDegrees == 0) {
            return nv21;
        }
        byte[] out = new byte[nv21.length];
        int frameSize = width * height;
        if (rotationDegrees == 180) {
            for (int i = 0; i < frameSize; i++) {
                out[i] = nv21[frameSize - 1 - i];
            }
            for (int i = 0; i < frameSize / 2; i += 2) {
                int src = frameSize + (frameSize / 2 - 2 - i);
                out[frameSize + i] = nv21[src];
                out[frameSize + i + 1] = nv21[src + 1];
            }
            return out;
        }

        if (rotationDegrees == 90) {
            int idx = 0;
            for (int x = 0; x < width; x++) {
                for (int y = height - 1; y >= 0; y--) {
                    out[idx++] = nv21[y * width + x];
                }
            }
            idx = frameSize;
            for (int x = 0; x < width; x += 2) {
                for (int y = height / 2 - 1; y >= 0; y--) {
                    int src = frameSize + y * width + x;
                    out[idx++] = nv21[src];
                    out[idx++] = nv21[src + 1];
                }
            }
            return out;
        }

        // 270 degrees
        int idx = 0;
        for (int x = width - 1; x >= 0; x--) {
            for (int y = 0; y < height; y++) {
                out[idx++] = nv21[y * width + x];
            }
        }
        idx = frameSize;
        for (int x = width - 2; x >= 0; x -= 2) {
            for (int y = 0; y < height / 2; y++) {
                int src = frameSize + y * width + x;
                out[idx++] = nv21[src];
                out[idx++] = nv21[src + 1];
            }
        }
        return out;
    }

    private static byte[] yuv420ToJpeg(Image image, int quality, int rotationDegrees) {
        int width = image.getWidth();
        int height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        byte[] nv21 = new byte[width * height * 3 / 2];
        int pos = 0;
        for (int r = 0; r < height; r++) {
            yBuf.position(r * yRowStride);
            yBuf.get(nv21, pos, width);
            pos += width;
        }
        int chromaHeight = height / 2;
        int chromaWidth = width / 2;
        for (int r = 0; r < chromaHeight; r++) {
            for (int c = 0; c < chromaWidth; c++) {
                int uvIndex = r * uvRowStride + c * uvPixelStride;
                nv21[pos++] = vBuf.get(uvIndex);
                nv21[pos++] = uBuf.get(uvIndex);
            }
        }

        byte[] rotated = rotateNv21(nv21, width, height, rotationDegrees);
        int outW = (rotationDegrees == 90 || rotationDegrees == 270) ? height : width;
        int outH = (rotationDegrees == 90 || rotationDegrees == 270) ? width : height;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        YuvImage yuvImage = new YuvImage(rotated, ImageFormat.NV21, outW, outH, null);
        if (!yuvImage.compressToJpeg(new Rect(0, 0, outW, outH), quality, out)) {
            return null;
        }
        return out.toByteArray();
    }

    private static boolean supportsFps(CameraCharacteristics chars, int minTargetFps) {
        Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return false;
        }
        for (Range<Integer> r : ranges) {
            if (r.getUpper() >= minTargetFps) {
                return true;
            }
        }
        return false;
    }

    private static Range<Integer> findBestFpsRange(CameraCharacteristics chars, int targetFps) {
        Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() <= targetFps) {
                if (best == null || r.getUpper() > best.getUpper()
                        || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                    best = r;
                }
            }
        }
        return best;
    }

    private static int[] resolveQualityProfile(Context context, CameraCharacteristics chars, String qualityOption) {
        if ("1080p60".equals(qualityOption)) {
            return new int[]{1920, 1080, 16, 92, 60};
        }
        if ("1080p".equals(qualityOption)) {
            return new int[]{1920, 1080, 33, 88, 30};
        }
        if ("720p".equals(qualityOption)) {
            return new int[]{1280, 720, 33, 82, 30};
        }
        if ("480p".equals(qualityOption)) {
            return new int[]{640, 480, 50, 75, 20};
        }
        // "auto": adapt to device hardware capability
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        boolean lowRam = am != null && am.isLowRamDevice();
        Integer hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        boolean isLegacy = hwLevel != null && hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
        if (lowRam) {
            return new int[]{640, 480, 50, 75, 20};
        }
        if (isLegacy) {
            return new int[]{1280, 720, 50, 78, 20};
        }
        if (supportsFps(chars, 60)) {
            return new int[]{1920, 1080, 16, 92, 60};
        }
        return new int[]{1920, 1080, 33, 88, 30};
    }

    private static Size chooseBestSize(CameraCharacteristics chars, int targetWidth, int targetHeight) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            return new Size(640, 480);
        }
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) {
            return new Size(640, 480);
        }
        Size best = null;
        int bestArea = -1;
        for (Size s : sizes) {
            if (s.getWidth() > targetWidth || s.getHeight() > targetHeight) {
                continue;
            }
            int area = s.getWidth() * s.getHeight();
            if (area > bestArea) {
                best = s;
                bestArea = area;
            }
        }
        return best != null ? best : sizes[sizes.length - 1];
    }

    private void runNetworkLoop(String host) {
        try {
            Socket sock = new Socket();
            socket = sock;
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress(host, CAMERA_PORT), 3000);
            DataOutputStream out = new DataOutputStream(sock.getOutputStream());

            String deviceName = Build.MODEL != null ? Build.MODEL.replace('\n', ' ').trim() : "Android";
            byte[] headerBytes = ("DEVICE:" + deviceName + "\n").getBytes("UTF-8");
            out.write(headerBytes);
            out.flush();

            while (running.get() && !Thread.currentThread().isInterrupted()) {
                byte[] jpeg = frameQueue.take();
                if (!running.get()) {
                    break;
                }
                out.writeInt(FRAME_MAGIC);
                out.writeInt(jpeg.length);
                out.writeInt(0);
                out.write(jpeg);
                out.flush();
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            if (running.get()) {
                LimeLog.warning("CameraStreamClient: network error: " + e.getMessage());
            }
        } finally {
            closeSocket();
        }
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {}
        }
    }

    public void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        frameQueue.clear();
        closeSocket();
        if (captureSession != null) {
            try {
                captureSession.close();
            } catch (Exception ignored) {}
            captureSession = null;
        }
        if (cameraDevice != null) {
            try {
                cameraDevice.close();
            } catch (Exception ignored) {}
            cameraDevice = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Exception ignored) {}
            imageReader = null;
        }
        if (networkThread != null) {
            networkThread.interrupt();
            networkThread = null;
        }
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
            cameraHandler = null;
        }
    }
}
