package com.virtualcamera.probe;

import android.app.Activity;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Unprivileged Camera2 client: streams YUV, takes one JPEG, stores raw evidence. */
public class ProbeActivity extends Activity {
    private static final String TAG = "VcamProbe";
    private static final int YUV = 0x23, JPEG = 0x100;
    private Handler handler;
    private CameraDevice device;
    private boolean started;
    private int frames;
    private long first;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        HandlerThread thread = new HandlerThread("probe");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Android only grants the camera to a foreground app, so wait for the window focus. */
    @Override public void onWindowFocusChanged(boolean focused) {
        if (!focused || started) return;
        started = true;
        open();
    }

    private void open() {
        final String id = getIntent().getStringExtra("id");
        final int w = getIntent().getIntExtra("w", 1280), h = getIntent().getIntExtra("h", 720);
        final int max = getIntent().getIntExtra("frames", 20);
        try {
            CameraManager manager = (CameraManager) getSystemService("camera");
            Log.i(TAG, "IDS " + Arrays.toString(manager.getCameraIdList()));
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Log.i(TAG, "FACING " + c.get(CameraCharacteristics.LENS_FACING) + " SIZES "
                    + Arrays.toString(c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(YUV)) + " FPS " + Arrays.toString(
                    c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)));
            final ImageReader yuv = ImageReader.newInstance(w, h, YUV, 4);
            final ImageReader jpeg = ImageReader.newInstance(w, h, JPEG, 2);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    device = d;
                    Log.i(TAG, "OPENED");
                    stream(yuv, jpeg, max);
                }
                @Override public void onDisconnected(CameraDevice d) { Log.i(TAG, "DISCONNECTED"); d.close(); }
                @Override public void onError(CameraDevice d, int e) { Log.e(TAG, "ERROR " + e); d.close(); }
            }, handler);
        } catch (Exception e) {
            Log.e(TAG, "FAILED", e);
        }
    }

    private void stream(final ImageReader yuv, final ImageReader jpeg, final int max) {
        try {
            device.createCaptureSession(Arrays.asList(yuv.getSurface(), jpeg.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(final CameraCaptureSession session) {
                    try {
                        Log.i(TAG, "CONFIGURED");
                        jpeg.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                            @Override public void onImageAvailable(ImageReader r) {
                                Image image = r.acquireNextImage();
                                ByteBuffer b = image.getPlanes()[0].getBuffer();
                                byte[] bytes = new byte[b.remaining()];
                                b.get(bytes);
                                image.close();
                                save("photo.jpg", bytes);
                                Log.i(TAG, "JPEG " + bytes.length);
                                session.close();
                                device.close();
                                Log.i(TAG, "DONE");
                                finish();
                            }
                        }, handler);
                        yuv.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                            @Override public void onImageAvailable(ImageReader r) {
                                Image image = r.acquireNextImage();
                                if (image == null) return;
                                if (frames >= max) { image.close(); return; }
                                long now = System.nanoTime();
                                if (frames == 0) first = now;
                                if (max <= 60) save("f" + frames + ".yuv", i420(image));
                                image.close();
                                frames++;
                                if (frames < max) return;
                                Log.i(TAG, "FRAMES " + frames + " fps="
                                        + (frames - 1) * 1e9 / (now - first));
                                try {
                                    CaptureRequest.Builder still = device.createCaptureRequest(
                                            CameraDevice.TEMPLATE_STILL_CAPTURE);
                                    still.addTarget(jpeg.getSurface());
                                    session.capture(still.build(), null, handler);
                                } catch (Exception e) { Log.e(TAG, "FAILED", e); }
                            }
                        }, handler);
                        CaptureRequest.Builder preview =
                                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        preview.addTarget(yuv.getSurface());
                        session.setRepeatingRequest(preview.build(), null, handler);
                    } catch (Exception e) { Log.e(TAG, "FAILED", e); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) { Log.e(TAG, "CONFIGURE FAILED"); }
            }, handler);
        } catch (Exception e) { Log.e(TAG, "FAILED", e); }
    }

    private static byte[] i420(Image image) {
        int w = image.getWidth(), h = image.getHeight(), at = 0;
        byte[] out = new byte[w * h * 3 / 2];
        for (int p = 0; p < 3; p++) {
            Image.Plane plane = image.getPlanes()[p];
            ByteBuffer b = plane.getBuffer();
            int pw = p == 0 ? w : w / 2, ph = p == 0 ? h : h / 2;
            byte[] row = new byte[(pw - 1) * plane.getPixelStride() + 1];
            for (int y = 0; y < ph; y++) {
                b.position(y * plane.getRowStride());
                b.get(row);
                for (int x = 0; x < pw; x++) out[at++] = row[x * plane.getPixelStride()];
            }
        }
        return out;
    }

    private void save(String name, byte[] bytes) {
        try {
            FileOutputStream out = new FileOutputStream(new File(getFilesDir(), name));
            out.write(bytes);
            out.close();
        } catch (java.io.IOException e) { Log.e(TAG, "SAVE FAILED", e); }
    }
}
