package com.virtualcamera.broker;

import android.graphics.SurfaceTexture;
import android.util.Log;
import android.view.Surface;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Playback state and the single thread that decodes and draws. It works only while an app has the
 * camera open; every time the camera opens, the video begins at the chosen start point.
 */
final class Player extends Thread {
    private static final long TICK_NS = 1000000000L / Broker.FPS;
    private static final long LATE_US = 200000;

    private final ArrayDeque<Runnable> orders = new ArrayDeque<Runnable>();

    // Only touched by this thread, except volatile fields, which status() reads.
    private volatile VideoDecoder.Info video;
    private volatile boolean playing = true;
    private volatile boolean loop = true;
    private volatile long startUs;
    private volatile long positionUs;
    private volatile String fit = "fill";
    private volatile int rotation;
    private volatile boolean mirror;
    private volatile String error = "";
    private volatile int streamId = -1;
    private volatile long frames;

    private Surface surface;
    private FrameRenderer renderer;
    private VideoDecoder decoder;
    private long nextUs = -1; // One-off position asked for while the camera was closed.
    private long seekUs = -1;
    private long anchorUs;
    private boolean ended;

    Player() {
        super("vcam-player");
    }

    // ---- Called from other threads ----

    void openStream(final int id, final Surface target, final int width, final int height) {
        post(new Runnable() {
            @Override public void run() {
                shut();
                streamId = id;
                surface = target;
                try {
                    renderer = new FrameRenderer(target, width, height);
                    // The service gives up on the camera if the first frame is late.
                    renderer.draw(null, fit, rotation, mirror);
                    openVideo();
                } catch (Exception e) {
                    fail(e);
                }
            }
        });
    }

    void closeStream(final int id) {
        CountDownLatch done = post(new Runnable() {
            @Override public void run() {
                if (id == streamId) shut();
            }
        });
        await(done);
    }

    /** Runs one order from the panel and returns the resulting status as JSON. */
    String execute(String line) {
        final String[] parts = line.trim().split(" ", 2);
        final String value = parts.length > 1 ? parts[1] : "";
        if (!parts[0].equals("STATUS")) {
            await(post(new Runnable() {
                @Override public void run() {
                    try {
                        apply(parts[0], value);
                    } catch (Exception e) {
                        fail(e);
                    }
                }
            }));
        }
        return status();
    }

    private CountDownLatch post(final Runnable order) {
        final CountDownLatch done = new CountDownLatch(1);
        synchronized (orders) {
            orders.add(new Runnable() {
                @Override public void run() {
                    order.run();
                    done.countDown();
                }
            });
            orders.notifyAll();
        }
        return done;
    }

    private static void await(CountDownLatch done) {
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String status() {
        VideoDecoder.Info v = video;
        return "{\"video\":" + (v != null) + ",\"width\":" + (v == null ? 0 : v.width)
                + ",\"height\":" + (v == null ? 0 : v.height)
                + ",\"duration\":" + (v == null ? 0 : v.durationUs / 1000)
                + ",\"position\":" + positionUs / 1000 + ",\"start\":" + startUs / 1000
                + ",\"playing\":" + playing + ",\"loop\":" + loop + ",\"mirror\":" + mirror
                + ",\"rotation\":" + rotation + ",\"fit\":\"" + fit + "\",\"open\":"
                + (streamId >= 0) + ",\"frames\":" + frames + ",\"error\":\"" + error + "\"}";
    }

    // ---- Player thread ----

    private void apply(String order, String value) throws Exception {
        if (order.equals("LOAD")) {
            VideoDecoder.Info loaded = VideoDecoder.inspect(value); // Keeps the old one if it fails.
            video = loaded;
            error = "";
            startUs = 0;
            nextUs = -1;
            positionUs = 0;
            openVideo();
        } else if (order.equals("PLAY")) {
            if (ended) seek(startUs);
            playing = true;
            anchorUs = nowUs() - positionUs;
        } else if (order.equals("PAUSE")) {
            playing = false;
        } else if (order.equals("STOP")) {
            playing = false;
            seek(startUs);
        } else if (order.equals("SEEK")) {
            seek(clamp(Long.parseLong(value) * 1000));
        } else if (order.equals("START")) {
            startUs = clamp(Long.parseLong(value) * 1000);
            if (streamId < 0) seek(startUs);
        } else if (order.equals("LOOP")) {
            loop = value.equals("1");
        } else if (order.equals("MIRROR")) {
            mirror = value.equals("1");
        } else if (order.equals("ROTATE")) {
            rotation = ((Integer.parseInt(value) / 90) % 4 + 4) % 4 * 90;
        } else if (order.equals("FIT")) {
            if (!value.equals("fit") && !value.equals("fill") && !value.equals("stretch")) {
                throw new IllegalArgumentException("Ajuste desconocido");
            }
            fit = value;
        } else {
            throw new IllegalArgumentException("Orden desconocida");
        }
    }

    private long clamp(long us) {
        long last = video == null ? 0 : Math.max(0, video.durationUs - 500000);
        return Math.max(0, Math.min(us, last));
    }

    private void seek(long us) {
        ended = false;
        positionUs = us;
        if (decoder == null) {
            nextUs = us;
            return;
        }
        decoder.seek(us);
        seekUs = us;
    }

    private void openVideo() throws Exception {
        closeVideo();
        if (renderer == null || video == null) return;
        decoder = new VideoDecoder();
        decoder.open(video.path, renderer.input());
        error = "";
        ended = false;
        seekUs = nextUs >= 0 ? nextUs : startUs;
        nextUs = -1;
        positionUs = seekUs;
        if (seekUs > 0) decoder.seek(seekUs);
    }

    private void closeVideo() {
        if (decoder != null) decoder.close();
        decoder = null;
        if (renderer != null) renderer.forgetFrame();
    }

    private void shut() {
        closeVideo();
        if (renderer != null) renderer.close();
        renderer = null;
        if (surface != null) surface.release();
        surface = null;
        streamId = -1;
        positionUs = startUs;
    }

    private void fail(Exception e) {
        Log.e(Broker.TAG, "Player error", e);
        String text = e.getMessage() == null ? e.toString() : e.getMessage();
        error = text.replaceAll("[\\\\\"\\p{Cntrl}]", " ");
    }

    private static long nowUs() {
        return System.nanoTime() / 1000;
    }

    /** Loads the drawing code and shaders before any app is waiting for a frame. */
    private static void warmUp() {
        SurfaceTexture unused = new SurfaceTexture(false);
        unused.setDefaultBufferSize(64, 64);
        Surface target = new Surface(unused);
        try {
            FrameRenderer first = new FrameRenderer(target, 64, 64);
            first.draw(null, "fill", 0, false);
            first.close();
        } catch (RuntimeException e) {
            Log.e(Broker.TAG, "Warm-up failed", e);
        } finally {
            target.release();
            unused.release();
        }
    }

    @Override public void run() {
        warmUp();
        long tick = System.nanoTime();
        while (true) {
            try {
                Runnable order;
                while ((order = next()) != null) order.run();
                if (renderer == null) {
                    tick = System.nanoTime();
                    continue;
                }
                if (decoder != null) advance();
                renderer.draw(video, fit, rotation, mirror);
                frames++;
                tick += TICK_NS;
                long wait = tick - System.nanoTime();
                if (wait > 0) {
                    Thread.sleep(wait / 1000000, (int) (wait % 1000000));
                } else if (wait < -5 * TICK_NS) {
                    tick = System.nanoTime();
                }
            } catch (Exception e) {
                fail(e);
                closeVideo();
            }
        }
    }

    /** Next pending order. Blocks only while the camera is closed. */
    private Runnable next() throws InterruptedException {
        synchronized (orders) {
            while (orders.isEmpty() && renderer == null) orders.wait();
            return orders.poll();
        }
    }

    private void advance() throws InterruptedException {
        if (seekUs >= 0) {
            long limit = nowUs() + 25000; // Keep the picture alive during long seeks.
            while (nowUs() < limit) {
                if (!decoder.poll(5000)) {
                    if (decoder.ended()) finish();
                    if (ended || seekUs < 0) return;
                    continue;
                }
                boolean wanted = decoder.timeUs() >= seekUs - 1000;
                long time = decoder.timeUs();
                decoder.release(wanted);
                if (!wanted) continue;
                renderer.latch();
                positionUs = time;
                anchorUs = nowUs() - time;
                seekUs = -1;
                return;
            }
            return;
        }
        if (!playing || ended) return;
        long clock = nowUs() - anchorUs;
        boolean show = false;
        while (decoder.poll(0) && decoder.timeUs() <= clock) {
            long time = decoder.timeUs();
            boolean late = clock - time > 1000000L / Broker.FPS && clock - time < LATE_US;
            decoder.release(!late); // Skip a frame that is already due to be replaced.
            positionUs = time;
            if (late) continue;
            show = true;
            if (clock - time >= LATE_US) anchorUs = nowUs() - time; // Too slow: do not pile up.
            break;
        }
        if (show) renderer.latch();
        if (decoder.ended()) finish();
    }

    private void finish() {
        if (loop) {
            seek(startUs);
        } else {
            ended = true;
            playing = false;
            seekUs = -1;
        }
    }
}
