package com.limelight.nvstream;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;

import com.limelight.LimeLog;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streams raw 48 kHz mono 16-bit PCM microphone audio to Sunshine's virtual mic receiver.
 */
public class MicStreamClient {
    private static final int MIC_PORT = 48016;
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_BYTES = 1920; // 20 ms at 48 kHz, 16-bit mono

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread workerThread;
    private Socket socket;
    private AudioRecord audioRecord;
    private AudioManager audioManager;
    private boolean bluetoothScoActive = false;

    public void start(final Context context, final String host, final boolean useBluetoothMic) {
        if (host == null || host.isEmpty() || !running.compareAndSet(false, true)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            running.set(false);
            return;
        }

        final Context appContext = context.getApplicationContext();
        workerThread = new Thread(() -> runLoop(appContext, host, useBluetoothMic), "MicStreamClient");
        workerThread.start();
    }

    public void stop() {
        running.set(false);
        final Socket s = socket;
        socket = null;
        final AudioRecord rec = audioRecord;
        audioRecord = null;
        final Thread worker = workerThread;
        workerThread = null;
        if (worker != null) {
            worker.interrupt();
        }
        Thread stopThread = new Thread(() -> {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
            if (rec != null) {
                try {
                    rec.stop();
                } catch (Exception ignored) {
                }
                try {
                    rec.release();
                } catch (Exception ignored) {
                }
            }
            cleanupBluetoothRouting();
        }, "MicStreamStop");
        stopThread.setDaemon(true);
        stopThread.start();
    }

    private void setupBluetoothRouting(Context context) {
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                for (AudioDeviceInfo dev : audioManager.getAvailableCommunicationDevices()) {
                    int type = dev.getType();
                    if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                        if (audioManager.setCommunicationDevice(dev)) {
                            bluetoothScoActive = true;
                        }
                        break;
                    }
                }
            } else if (audioManager.isBluetoothScoAvailableOffCall()) {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
                bluetoothScoActive = true;
            }
        } catch (Exception e) {
            LimeLog.warning("MicStreamClient Bluetooth routing failed: " + e.getMessage());
        }
    }

    private synchronized void cleanupBluetoothRouting() {
        if (audioManager == null || !bluetoothScoActive) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            } else {
                audioManager.setBluetoothScoOn(false);
                audioManager.stopBluetoothSco();
            }
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {
        }
        bluetoothScoActive = false;
    }

    private void runLoop(Context context, String host, boolean useBluetoothMic) {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        int bufSize = Math.max(minBuf, FRAME_BYTES * 4);

        try {
            if (useBluetoothMic) {
                setupBluetoothRouting(context);
            }

            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufSize
            );
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                LimeLog.warning("MicStreamClient: AudioRecord failed to initialize");
                return;
            }

            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, MIC_PORT), 3000);

            OutputStream out = socket.getOutputStream();
            String deviceName = (Build.MODEL != null && !Build.MODEL.trim().isEmpty())
                    ? Build.MODEL.trim()
                    : "Android";
            out.write(("MIC " + deviceName + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            audioRecord.startRecording();
            byte[] buffer = new byte[FRAME_BYTES];
            while (running.get()) {
                int read = audioRecord.read(buffer, 0, buffer.length);
                if (read > 0) {
                    out.write(buffer, 0, read);
                } else if (read < 0) {
                    break;
                }
            }
        } catch (Exception e) {
            if (running.get()) {
                LimeLog.warning("MicStreamClient error: " + e.getMessage());
            }
        } finally {
            running.set(false);
            if (audioRecord != null) {
                try {
                    audioRecord.stop();
                } catch (Exception ignored) {
                }
                try {
                    audioRecord.release();
                } catch (Exception ignored) {
                }
                audioRecord = null;
            }
            cleanupBluetoothRouting();
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
                socket = null;
            }
        }
    }
}
