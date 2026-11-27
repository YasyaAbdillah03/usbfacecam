package com.usbfacecam.hd;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;

/**
 * Koneksi TCP ke aplikasi PC lewat terowongan "adb reverse" (127.0.0.1:4747).
 * Protokol sama dengan aplikasi PC: "UFCS" (status JSON) dan "UFCM" (frame JPEG).
 */
final class UsbLink {

    interface Listener {
        void onConnectionChanged(boolean connected);

        void onCommand(JSONObject command);
    }

    /** ByteArrayOutputStream yang buffer internalnya bisa dibaca langsung (tanpa salinan). */
    static final class FrameBuffer extends ByteArrayOutputStream {
        FrameBuffer(int size) {
            super(size);
        }

        byte[] raw() {
            return buf;
        }

        int length() {
            return count;
        }
    }

    static final int HEADER_BYTES = 20;

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final int port;
    private final Listener listener;
    private final Object writeLock = new Object();

    private volatile boolean running;
    private volatile boolean connected;
    private volatile Socket socket;
    private volatile OutputStream out;
    private Thread thread;

    UsbLink(int port, Listener listener) {
        this.port = port;
        this.listener = listener;
    }

    boolean isConnected() {
        return connected;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "usb-link");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        closeSocket();
        if (thread != null) thread.interrupt();
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        out = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void loop() {
        while (running) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                s.setTcpNoDelay(true);
                socket = s;
                out = s.getOutputStream();
                connected = true;
                listener.onConnectionChanged(true);

                BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF8));
                String line;
                while (running && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.length() == 0) continue;
                    try {
                        listener.onCommand(new JSONObject(line));
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            } finally {
                boolean wasConnected = connected;
                connected = false;
                closeSocket();
                if (s != null) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                if (wasConnected) listener.onConnectionChanged(false);
            }
            if (!running) break;
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    void sendStatus(JSONObject json) {
        OutputStream o = out;
        if (o == null) return;
        byte[] payload = json.toString().getBytes(UTF8);
        byte[] msg = new byte[8 + payload.length];
        msg[0] = 'U';
        msg[1] = 'F';
        msg[2] = 'C';
        msg[3] = 'S';
        putInt(msg, 4, payload.length);
        System.arraycopy(payload, 0, msg, 8, payload.length);
        write(o, msg, msg.length);
    }

    /**
     * fb harus diawali HEADER_BYTES byte kosong yang disisakan, diikuti data JPEG.
     * Format kawat: "UFCM" + seq(4) + lebar(2) + tinggi(2) + aspek(1) + sisi(1) + flags(1) + rotasi(1) + panjangJpeg(4)
     */
    void sendFrame(FrameBuffer fb, int seq, int width, int height, int aspectCode, int facingCode, int flags, int rotation) {
        OutputStream o = out;
        if (o == null) return;
        byte[] b = fb.raw();
        int jpegLen = fb.length() - HEADER_BYTES;
        b[0] = 'U';
        b[1] = 'F';
        b[2] = 'C';
        b[3] = 'M';
        putInt(b, 4, seq);
        b[8] = (byte) (width >> 8);
        b[9] = (byte) width;
        b[10] = (byte) (height >> 8);
        b[11] = (byte) height;
        b[12] = (byte) aspectCode;
        b[13] = (byte) facingCode;
        b[14] = (byte) flags;
        b[15] = (byte) rotation;
        putInt(b, 16, jpegLen);
        write(o, b, fb.length());
    }

    private void write(OutputStream o, byte[] data, int len) {
        try {
            synchronized (writeLock) {
                o.write(data, 0, len);
                o.flush();
            }
        } catch (IOException e) {
            closeSocket(); // memicu loop() untuk menyambung ulang
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
