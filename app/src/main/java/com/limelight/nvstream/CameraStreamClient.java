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

    private static final class FramePacket {
        final byte[] jpeg;
        final int rotation;

        FramePacket(byte[] jpeg, int rotation) {
            this.jpeg = jpeg;
            this.rotation = rotation;
        }
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final LinkedBlockingQueue<FramePacket> frameQueue = new LinkedBlockingQueue<>(2);
    private byte[] reusableNv21;
    private final ByteArrayOutputStream reusableJpegOut = new ByteArrayOutputStream(128 * 1024);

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
                        byte[] jpeg = yuv420ToJpeg(image, jpegQuality);
                        if (jpeg != null) {
                            FramePacket pkt = new FramePacket(jpeg, rotDeg);
                            while (!frameQueue.offer(pkt)) {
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
        } catch (CameraAccessException | SecurityException | IllegalArgumentException | IllegalStateException e) {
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

    private byte[] yuv420ToJpeg(Image image, int quality) {
        int width = image.getWidth();
        int height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        int ySize = width * height;
        int needed = ySize * 3 / 2;
        if (reusableNv21 == null || reusableNv21.length != needed) {
            reusableNv21 = new byte[needed];
        }
        byte[] nv21 = reusableNv21;

        if (yRowStride == width) {
            yBuf.position(0);
            yBuf.get(nv21, 0, ySize);
        } else {
            int pos = 0;
            for (int r = 0; r < height; r++) {
                yBuf.position(r * yRowStride);
                yBuf.get(nv21, pos, width);
                pos += width;
            }
        }

        int chromaHeight = height / 2;
        if (uvPixelStride == 2 && uvRowStride == width) {
            // Fast path for NV21/NV12 semi-planar buffers (1 bulk copy instead of 500k+ get() calls)
            int vRem = Math.min(vBuf.remaining(), ySize / 2);
            vBuf.position(0);
            vBuf.get(nv21, ySize, vRem);
            if (vRem < ySize / 2) {
                nv21[needed - 1] = uBuf.get(Math.max(0, uBuf.limit() - 1));
            }
        } else if (uvPixelStride == 2) {
            int pos = ySize;
            for (int r = 0; r < chromaHeight; r++) {
                int rowStart = r * uvRowStride;
                int copyLen = Math.min(width, vBuf.limit() - rowStart);
                vBuf.position(rowStart);
                vBuf.get(nv21, pos, copyLen);
                if (copyLen < width) {
                    nv21[pos + width - 1] = uBuf.get(Math.min(uBuf.limit() - 1, rowStart + width - 2));
                }
                pos += width;
            }
        } else {
            int pos = ySize;
            int chromaWidth = width / 2;
            for (int r = 0; r < chromaHeight; r++) {
                for (int c = 0; c < chromaWidth; c++) {
                    int uvIndex = r * uvRowStride + c * uvPixelStride;
                    nv21[pos++] = vBuf.get(uvIndex);
                    nv21[pos++] = uBuf.get(uvIndex);
                }
            }
        }

        reusableJpegOut.reset();
        YuvImage yuvImage = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        if (!yuvImage.compressToJpeg(new Rect(0, 0, width, height), quality, reusableJpegOut)) {
            return null;
        }
        return reusableJpegOut.toByteArray();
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
            return new int[]{1920, 1080, 16, 80, 60};
        }
        if ("1080p".equals(qualityOption)) {
            return new int[]{1920, 1080, 33, 82, 30};
        }
        if ("720p".equals(qualityOption)) {
            return new int[]{1280, 720, 33, 80, 30};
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
            return new int[]{1920, 1080, 16, 80, 60};
        }
        return new int[]{1920, 1080, 33, 82, 30};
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
                FramePacket pkt = frameQueue.take();
                if (!running.get()) {
                    break;
                }
                out.writeInt(FRAME_MAGIC);
                out.writeInt(pkt.jpeg.length);
                out.writeInt(pkt.rotation);
                out.write(pkt.jpeg);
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
        final Socket s = socket;
        socket = null;
        final CameraCaptureSession session = captureSession;
        captureSession = null;
        final CameraDevice device = cameraDevice;
        cameraDevice = null;
        final ImageReader reader = imageReader;
        imageReader = null;
        final Thread netThread = networkThread;
        networkThread = null;
        final HandlerThread camThread = cameraThread;
        cameraThread = null;
        cameraHandler = null;

        if (netThread != null) {
            netThread.interrupt();
        }

        Thread stopThread = new Thread(() -> {
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {}
            }
            if (session != null) {
                try {
                    session.close();
                } catch (Exception ignored) {}
            }
            if (device != null) {
                try {
                    device.close();
                } catch (Exception ignored) {}
            }
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {}
            }
            if (camThread != null) {
                camThread.quitSafely();
            }
        }, "CameraStreamStop");
        stopThread.setDaemon(true);
        stopThread.start();
    }
}
