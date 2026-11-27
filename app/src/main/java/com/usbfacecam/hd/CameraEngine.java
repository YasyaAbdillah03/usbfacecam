package com.usbfacecam.hd;

import android.Manifest;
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
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Menangkap video kamera (Camera2, YUV) lalu mengirim setiap frame sebagai JPEG ke PC.
 *
 * Alur: kamera -> ImageReader -> salin ke NV21 (thread kamera) -> JPEG + kirim (thread encoder).
 * Hanya frame TERBARU yang dipertahankan, jadi kalau PC/HP kewalahan frame lama dibuang
 * (video tetap "live", tidak menumpuk delay).
 */
final class CameraEngine {

    interface Callback {
        void onStats(String text);

        void onMessage(String text);
    }

    interface RotationSource {
        /** Nilai Surface.ROTATION_0..ROTATION_270 dari layar saat ini. */
        int displayRotation();
    }

    private static final class Frame {
        byte[] nv21;
        int w, h;
        int rotation;       // putaran searah jarum jam, satuan 90 derajat
        int aspect;         // 0 = 1:1, 1 = 4:3, 2 = full
        boolean back;
        boolean mirror;
        ArrayBlockingQueue<Frame> home;
    }

    private static final byte[] ZERO_HEADER = new byte[UsbLink.HEADER_BYTES];

    private final Context context;
    private final UsbLink link;
    private final RotationSource rotationSource;
    private final Callback callback;
    private final CameraManager cameraManager;

    private HandlerThread camThread;
    private Handler camHandler;
    private Thread encoderThread;

    private volatile boolean running;
    private volatile int gen;

    // pengaturan (bisa diubah dari PC)
    private volatile boolean backFacing = false;
    private volatile boolean mirror = true;
    private volatile boolean streaming = true;
    private volatile int aspectCode = 2;
    private volatile int targetHeight = 1080;
    private volatile int jpegQuality = 85;

    // sesi kamera aktif (hanya disentuh dari thread kamera)
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int sensorOrientation = 90;
    private volatile int frameW, frameH;

    private volatile ArrayBlockingQueue<Frame> pool = new ArrayBlockingQueue<Frame>(3);
    private volatile ArrayBlockingQueue<Frame> ready = new ArrayBlockingQueue<Frame>(3);

    private byte[] rowU = new byte[0];
    private byte[] rowV = new byte[0];

    CameraEngine(Context context, UsbLink link, RotationSource rotationSource, Callback callback) {
        this.context = context.getApplicationContext();
        this.link = link;
        this.rotationSource = rotationSource;
        this.callback = callback;
        this.cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
    }

    // ------------------------------------------------------------------ siklus hidup

    void start() {
        if (running) return;
        running = true;
        camThread = new HandlerThread("camera");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());

        encoderThread = new Thread(new Runnable() {
            @Override
            public void run() {
                encodeLoop();
            }
        }, "encoder");
        encoderThread.start();

        camHandler.post(new Runnable() {
            @Override
            public void run() {
                openInternal();
            }
        });
    }

    void stop() {
        running = false;
        if (encoderThread != null) encoderThread.interrupt();
        if (camHandler != null) {
            camHandler.post(new Runnable() {
                @Override
                public void run() {
                    closeInternal();
                    camThread.quitSafely();
                }
            });
        }
    }

    private void restart() {
        if (camHandler == null) return;
        camHandler.post(new Runnable() {
            @Override
            public void run() {
                closeInternal();
                if (running) openInternal();
            }
        });
    }

    // ------------------------------------------------------------------ perintah dari PC

    void handleCommand(JSONObject cmd) {
        String type = cmd.optString("type", "");
        if ("toggleFacing".equals(type)) {
            backFacing = !backFacing;
            mirror = !backFacing;
            restart();
        } else if ("setMirror".equals(type)) {
            mirror = cmd.optBoolean("mirror", mirror);
        } else if ("setStreaming".equals(type)) {
            streaming = cmd.optBoolean("streaming", streaming);
        } else if ("setAspect".equals(type)) {
            String m = cmd.optString("aspectMode", "full");
            aspectCode = "1:1".equals(m) ? 0 : ("4:3".equals(m) ? 1 : 2);
        } else if ("setResolution".equals(type)) {
            int h = cmd.optInt("height", targetHeight);
            if (h != targetHeight && h >= 240 && h <= 2160) {
                targetHeight = h;
                restart();
            }
        } else if ("setJpegQuality".equals(type)) {
            jpegQuality = Math.max(40, Math.min(100, cmd.optInt("quality", jpegQuality)));
        } else {
            return;
        }
        sendState();
    }

    void sendState() {
        try {
            JSONObject o = new JSONObject();
            o.put("deviceName", Build.MODEL);
            o.put("aspectMode", aspectCode == 0 ? "1:1" : (aspectCode == 1 ? "4:3" : "full"));
            o.put("facing", backFacing ? "back" : "front");
            o.put("mirror", mirror);
            o.put("streaming", streaming);
            o.put("height", targetHeight);
            o.put("quality", jpegQuality);
            link.sendStatus(o);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ kamera

    private String pickCamera(boolean back) throws CameraAccessException {
        int wanted = back ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
        for (String id : cameraManager.getCameraIdList()) {
            Integer facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == wanted) return id;
        }
        String[] all = cameraManager.getCameraIdList();
        return all.length > 0 ? all[0] : null;
    }

    private static Size pickSize(Size[] sizes, int wantHeight) {
        Size best = null;
        long bestScore = Long.MIN_VALUE;
        for (Size s : sizes) {
            boolean wide = Math.abs(s.getWidth() * 9 - s.getHeight() * 16) <= 16;
            long score;
            if (s.getHeight() == wantHeight && wide) {
                score = 1000000000L;
            } else if (s.getHeight() <= wantHeight) {
                score = (wide ? 500000000L : 0L) + (long) s.getWidth() * s.getHeight();
            } else {
                score = -((long) s.getWidth() * s.getHeight());
            }
            if (score > bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private static Range<Integer> pickFps(CameraCharacteristics cc) {
        Range<Integer>[] ranges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30) continue;
            if (best == null
                    || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                best = r;
            }
        }
        if (best == null) {
            for (Range<Integer> r : ranges) {
                if (best == null || r.getUpper() < best.getUpper()) best = r;
            }
        }
        return best;
    }

    private void openInternal() {
        final int myGen = ++gen;
        try {
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                callback.onMessage("Izin kamera belum diberikan");
                return;
            }
            String id = pickCamera(backFacing);
            if (id == null) {
                callback.onMessage("Kamera tidak ditemukan");
                return;
            }
            CameraCharacteristics cc = cameraManager.getCameraCharacteristics(id);
            Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so == null ? 90 : so;

            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888), targetHeight);
            if (size == null) {
                callback.onMessage("Kamera tidak mendukung YUV");
                return;
            }
            frameW = size.getWidth();
            frameH = size.getHeight();

            final Range<Integer> fps = pickFps(cc);
            int[] afModes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            boolean af = false;
            if (afModes != null) {
                for (int m : afModes) {
                    if (m == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO) af = true;
                }
            }
            final boolean afVideo = af;

            // buffer frame baru sesuai ukuran
            ArrayBlockingQueue<Frame> newPool = new ArrayBlockingQueue<Frame>(3);
            for (int i = 0; i < 3; i++) {
                Frame f = new Frame();
                f.nv21 = new byte[frameW * frameH * 3 / 2];
                f.home = newPool;
                newPool.add(f);
            }
            pool = newPool;
            ready = new ArrayBlockingQueue<Frame>(3);

            reader = ImageReader.newInstance(frameW, frameH, ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader r) {
                    onImage(r);
                }
            }, camHandler);

            cameraManager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (myGen != gen || !running) {
                        camera.close();
                        return;
                    }
                    device = camera;
                    createSession(myGen, fps, afVideo);
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    if (device == camera) device = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    camera.close();
                    if (device == camera) device = null;
                    callback.onMessage("Kamera error (" + error + "), mencoba lagi...");
                    if (myGen == gen && running && camHandler != null) {
                        camHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (myGen == gen && running) {
                                    closeInternal();
                                    openInternal();
                                }
                            }
                        }, 1500);
                    }
                }
            }, camHandler);
        } catch (Exception e) {
            callback.onMessage("Gagal membuka kamera: " + e.getMessage());
        }
    }

    private void createSession(final int myGen, final Range<Integer> fps, final boolean afVideo) {
        try {
            device.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (myGen != gen || !running) {
                                s.close();
                                return;
                            }
                            session = s;
                            try {
                                CaptureRequest.Builder b;
                                try {
                                    b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                } catch (Exception e) {
                                    b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                }
                                b.addTarget(reader.getSurface());
                                if (afVideo) {
                                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                }
                                if (fps != null) {
                                    b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
                                }
                                s.setRepeatingRequest(b.build(), null, camHandler);
                                callback.onMessage("Kamera aktif " + frameW + "x" + frameH);
                            } catch (Exception e) {
                                callback.onMessage("Gagal memulai kamera: " + e.getMessage());
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            callback.onMessage("Konfigurasi kamera gagal (resolusi tidak didukung?)");
                        }
                    }, camHandler);
        } catch (Exception e) {
            callback.onMessage("Gagal membuat sesi kamera: " + e.getMessage());
        }
    }

    private void closeInternal() {
        gen++;
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        session = null;
        device = null;
        reader = null;
    }

    // ------------------------------------------------------------------ frame

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            if (!streaming || !link.isConnected()) return;

            ArrayBlockingQueue<Frame> p = pool;
            Frame f = p.poll();
            if (f == null) return; // encoder masih sibuk -> buang frame ini

            if (img.getWidth() * img.getHeight() * 3 / 2 != f.nv21.length) {
                p.offer(f);
                return;
            }
            toNv21(img, f.nv21);
            f.w = img.getWidth();
            f.h = img.getHeight();
            f.aspect = aspectCode;
            f.back = backFacing;
            f.mirror = mirror;

            int deg = rotationSource.displayRotation() * 90;
            int rot = backFacing ? (sensorOrientation - deg + 360) % 360 : (sensorOrientation + deg) % 360;
            f.rotation = rot / 90;

            ArrayBlockingQueue<Frame> q = ready;
            Frame old;
            while ((old = q.poll()) != null) old.home.offer(old); // simpan hanya yang terbaru
            q.offer(f);
        } catch (Exception ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    /** YUV_420_888 -> NV21 (memperhitungkan rowStride / pixelStride). */
    private void toNv21(Image img, byte[] dst) {
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();

        ByteBuffer yb = planes[0].getBuffer().duplicate();
        int yrs = planes[0].getRowStride();
        if (yrs == w) {
            yb.position(0);
            yb.get(dst, 0, w * h);
        } else {
            for (int r = 0; r < h; r++) {
                yb.position(r * yrs);
                yb.get(dst, r * w, w);
            }
        }

        ByteBuffer ub = planes[1].getBuffer().duplicate();
        ByteBuffer vb = planes[2].getBuffer().duplicate();
        int urs = planes[1].getRowStride();
        int vrs = planes[2].getRowStride();
        int ups = planes[1].getPixelStride();
        int vps = planes[2].getPixelStride();
        if (rowU.length < urs) rowU = new byte[urs];
        if (rowV.length < vrs) rowV = new byte[vrs];

        int o = w * h;
        int cw = w / 2;
        for (int r = 0; r < h / 2; r++) {
            int up = r * urs;
            int vp = r * vrs;
            int ul = Math.min(urs, ub.limit() - up);
            int vl = Math.min(vrs, vb.limit() - vp);
            ub.position(up);
            ub.get(rowU, 0, ul);
            vb.position(vp);
            vb.get(rowV, 0, vl);
            for (int c = 0; c < cw; c++) {
                dst[o++] = rowV[c * vps];
                dst[o++] = rowU[c * ups];
            }
        }
    }

    private static Rect cropRect(int w, int h, int aspect) {
        if (aspect == 0) {
            int s = h & ~1;
            int x = ((w - s) / 2) & ~1;
            return new Rect(x, 0, x + s, s);
        }
        if (aspect == 1) {
            int cw = ((h * 4) / 3) & ~1;
            if (cw < w) {
                int x = ((w - cw) / 2) & ~1;
                return new Rect(x, 0, x + cw, h);
            }
        }
        return new Rect(0, 0, w, h);
    }

    private void encodeLoop() {
        UsbLink.FrameBuffer fb = new UsbLink.FrameBuffer(1 << 20);
        long statStart = SystemClock.elapsedRealtime();
        int count = 0;
        long bytes = 0;
        int seq = 0;
        int lastW = 0, lastH = 0;

        while (running) {
            Frame f;
            try {
                f = ready.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }

            if (f != null) {
                try {
                    fb.reset();
                    fb.write(ZERO_HEADER, 0, ZERO_HEADER.length);
                    Rect r = cropRect(f.w, f.h, f.aspect);
                    YuvImage yuv = new YuvImage(f.nv21, ImageFormat.NV21, f.w, f.h, null);
                    if (yuv.compressToJpeg(r, jpegQuality, fb)) {
                        int ow = r.width();
                        int oh = r.height();
                        if ((f.rotation & 1) == 1) {
                            int t = ow;
                            ow = oh;
                            oh = t;
                        }
                        int flags = (f.mirror ? 1 : 0) | 4; // bit 4 = PC yang memutar/mencerminkan
                        link.sendFrame(fb, seq++, ow, oh, f.aspect, f.back ? 1 : 0, flags, f.rotation);
                        count++;
                        bytes += fb.length();
                        lastW = ow;
                        lastH = oh;
                    }
                } catch (Exception ignored) {
                } finally {
                    f.home.offer(f);
                }
            }

            long now = SystemClock.elapsedRealtime();
            if (now - statStart >= 1000) {
                double secs = (now - statStart) / 1000.0;
                String text = String.format(java.util.Locale.US, "%dx%d  |  %.0f FPS  |  %.1f MB/s",
                        lastW, lastH, count / secs, bytes / secs / 1048576.0);
                if (!link.isConnected()) text = "Menunggu PC...";
                else if (!streaming) text = "Siaran dijeda";
                callback.onStats(text);
                statStart = now;
                count = 0;
                bytes = 0;
            }
        }
    }
}
