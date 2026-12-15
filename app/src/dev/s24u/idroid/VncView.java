package dev.s24u.idroid;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal RFB 3.8 client for QEMU's VNC server on 127.0.0.1:5900 (raw encoding, pointer = touch). */
public class VncView extends View {
    private volatile Bitmap bmp;
    private int fbW, fbH;
    private int[] px;
    private volatile DataOutputStream out;
    private final Rect dst = new Rect();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private volatile boolean running;
    volatile int frames;
    private final ExecutorService tx = Executors.newSingleThreadExecutor();

    public VncView(Context c) { super(c); setBackgroundColor(0xFF000000); }

    void start() {
        if (running) return;
        running = true;
        new Thread(this::loop, "vnc").start();
    }

    void stop() { running = false; }

    private void loop() {
        while (running) {
            try (Socket s = new Socket("127.0.0.1", 5900)) {
                s.setTcpNoDelay(true);
                session(new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20)),
                        new DataOutputStream(s.getOutputStream()));
            } catch (IOException e) {
                out = null;
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            }
        }
    }

    private void session(DataInputStream in, DataOutputStream o) throws IOException {
        byte[] ver = new byte[12]; in.readFully(ver);
        o.write("RFB 003.008\n".getBytes()); o.flush();
        int nsec = in.readUnsignedByte();
        if (nsec == 0) throw new IOException("vnc refused");
        byte[] sec = new byte[nsec]; in.readFully(sec);
        o.writeByte(1); o.flush();                         // security: None
        if (in.readInt() != 0) throw new IOException("vnc auth failed");
        o.writeByte(1); o.flush();                         // ClientInit, shared
        fbW = in.readUnsignedShort(); fbH = in.readUnsignedShort();
        in.skipBytes(16); in.skipBytes(in.readInt());      // server pixel format + name
        // 32bpp little-endian true colour, R<<16 G<<8 B -> matches Android ARGB ints once alpha is set.
        o.writeByte(0); o.write(new byte[3]);
        o.writeByte(32); o.writeByte(24); o.writeByte(0); o.writeByte(1);
        o.writeShort(255); o.writeShort(255); o.writeShort(255);
        o.writeByte(16); o.writeByte(8); o.writeByte(0); o.write(new byte[3]);
        o.writeByte(2); o.writeByte(0); o.writeShort(2); o.writeInt(0); o.writeInt(-223); // raw + DesktopSize
        resize(fbW, fbH);
        out = o;
        request(false);
        byte[] row = new byte[0];
        while (running) {
            int type = in.readUnsignedByte();
            if (type == 0) {
                in.readUnsignedByte();
                int n = in.readUnsignedShort();
                for (int r = 0; r < n; r++) {
                    int x = in.readUnsignedShort(), y = in.readUnsignedShort(), w = in.readUnsignedShort(), h = in.readUnsignedShort();
                    int enc = in.readInt();
                    if (enc == -223) { resize(w, h); continue; }
                    if (enc != 0) throw new IOException("unexpected encoding " + enc);
                    if (row.length < w * 4) row = new byte[w * 4];
                    for (int j = 0; j < h; j++) {
                        in.readFully(row, 0, w * 4);
                        int base = (y + j) * fbW + x;
                        for (int i = 0, k = 0; i < w; i++, k += 4)
                            px[base + i] = 0xFF000000 | ((row[k + 2] & 0xFF) << 16) | ((row[k + 1] & 0xFF) << 8) | (row[k] & 0xFF);
                    }
                }
                Bitmap b = bmp;
                synchronized (this) { b.setPixels(px, 0, fbW, 0, 0, fbW, fbH); }
                frames++;
                postInvalidate();
                request(true);
            } else if (type == 1) {
                in.readUnsignedByte(); in.readUnsignedShort(); in.skipBytes(in.readUnsignedShort() * 6);
            } else if (type == 2) {
                // bell
            } else if (type == 3) {
                in.skipBytes(3); in.skipBytes(in.readInt());
            } else throw new IOException("unknown vnc message " + type);
        }
    }

    private void resize(int w, int h) {
        fbW = w; fbH = h; px = new int[w * h];
        synchronized (this) { bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); }
    }

    private void request(boolean incremental) throws IOException {
        DataOutputStream o = out; if (o == null) return;
        synchronized (o) {
            o.writeByte(3); o.writeByte(incremental ? 1 : 0);
            o.writeShort(0); o.writeShort(0); o.writeShort(fbW); o.writeShort(fbH); o.flush();
        }
    }

    @Override protected void onDraw(Canvas c) {
        Bitmap b = bmp; if (b == null) return;
        float s = Math.min(getWidth() / (float) fbW, getHeight() / (float) fbH);
        int w = (int) (fbW * s), h = (int) (fbH * s), l = (getWidth() - w) / 2, t = (getHeight() - h) / 2;
        dst.set(l, t, l + w, t + h);
        synchronized (this) { c.drawBitmap(b, null, dst, paint); }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        DataOutputStream o = out;
        if (o == null || dst.width() == 0) return true;
        int x = (int) ((e.getX() - dst.left) * fbW / dst.width()), y = (int) ((e.getY() - dst.top) * fbH / dst.height());
        x = Math.max(0, Math.min(fbW - 1, x)); y = Math.max(0, Math.min(fbH - 1, y));
        int act = e.getActionMasked();
        int mask = (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) ? 0 : 1;
        final int fx = x, fy = y;
        tx.execute(() -> {
            try { synchronized (o) { o.writeByte(5); o.writeByte(mask); o.writeShort(fx); o.writeShort(fy); o.flush(); } }
            catch (IOException ignored) { }
        });
        return true;
    }
}
