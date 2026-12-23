package com.virtualcamera.broker;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Draws the latest decoded frame into the camera Surface: scaling, rotation and mirroring. */
final class FrameRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final int TEXTURE_EXTERNAL = 0x8D65;
    private static final String VERTEX =
            "attribute vec2 aPosition; attribute vec2 aTexture; uniform mat4 uMatrix;"
            + "varying vec2 vTexture;"
            + "void main() { gl_Position = vec4(aPosition, 0.0, 1.0);"
            + " vTexture = (uMatrix * vec4(aTexture, 0.0, 1.0)).xy; }";
    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying vec2 vTexture; uniform samplerExternalOES uFrame;"
            + "void main() { gl_FragColor = vec4(texture2D(uFrame, vTexture).rgb, 1.0); }";

    private final EGLDisplay display;
    private final EGLContext context;
    private final EGLSurface window;
    private final int width;
    private final int height;
    private final int program;
    private final SurfaceTexture texture;
    private final Surface input;
    private final HandlerThread events = new HandlerThread("vcam-frames");
    private final float[] matrix = new float[16];
    private final FloatBuffer vertices =
            ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final Object lock = new Object();
    private int arrived;
    private boolean hasFrame;

    FrameRenderer(Surface output, int width, int height) {
        this.width = width;
        this.height = height;
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize");
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0);
        check(count[0] > 0, "eglChooseConfig");
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        window = EGL14.eglCreateWindowSurface(display, configs[0], output,
                new int[] {EGL14.EGL_NONE}, 0);
        check(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");
        EGL14.eglSwapInterval(display, 0); // Never block if the app stops asking for frames.

        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        int[] name = new int[1];
        GLES20.glGenTextures(1, name, 0);
        GLES20.glBindTexture(TEXTURE_EXTERNAL, name[0]);
        GLES20.glTexParameteri(TEXTURE_EXTERNAL, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(TEXTURE_EXTERNAL, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        texture = new SurfaceTexture(name[0]);
        events.start();
        texture.setOnFrameAvailableListener(this, new Handler(events.getLooper()));
        input = new Surface(texture);
    }

    Surface input() {
        return input;
    }

    @Override public void onFrameAvailable(SurfaceTexture t) {
        synchronized (lock) {
            arrived++;
            lock.notifyAll();
        }
    }

    /** Call right after the decoder released a frame for display. */
    void latch() throws InterruptedException {
        long limit = System.nanoTime() + 500000000L;
        synchronized (lock) {
            while (arrived == 0) {
                long left = (limit - System.nanoTime()) / 1000000;
                if (left <= 0) return;
                lock.wait(left);
            }
            arrived = 0;
        }
        texture.updateTexImage();
        texture.getTransformMatrix(matrix);
        hasFrame = true;
    }

    void forgetFrame() {
        hasFrame = false;
    }

    /**
     * Lays the video out on the upright portrait picture that apps will show, then turns that
     * picture counterclockwise by the sensor orientation (90) to obtain the camera image.
     */
    void draw(VideoDecoder.Info video, String fit, int rotation, boolean mirror) {
        GLES20.glViewport(0, 0, width, height);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (hasFrame && video != null) {
            boolean turned = rotation % 180 != 0;
            float w = turned ? video.height : video.width;
            float h = turned ? video.width : video.height;
            float sx = 1;
            float sy = 1;
            if (!fit.equals("stretch")) {
                float x = height / w; // The upright picture is height x width.
                float y = width / h;
                float scale = fit.equals("fill") ? Math.max(x, y) : Math.min(x, y);
                sx = w * scale / height;
                sy = h * scale / width;
            }
            vertices.clear();
            for (int i = 0; i < 4; i++) {
                float u = i & 1;
                float v = i >> 1;
                float x = u * 2 - 1;
                float y = v * 2 - 1;
                for (int turn = 0; turn < rotation; turn += 90) { // Clockwise.
                    float t = x;
                    x = y;
                    y = -t;
                }
                x *= mirror ? -sx : sx;
                y *= sy;
                vertices.put(-y).put(x).put(u).put(v);
            }
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMatrix"), 1, false,
                    matrix, 0);
            attribute("aPosition", 0);
            attribute("aTexture", 2);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        // Camera timestamps must keep increasing, also when the video loops or is paused.
        EGLExt.eglPresentationTimeANDROID(display, window, System.nanoTime());
        EGL14.eglSwapBuffers(display, window);
    }

    void close() {
        input.release();
        texture.release();
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, window);
        EGL14.eglDestroyContext(display, context);
        EGL14.eglReleaseThread();
        events.quit();
    }

    private void attribute(String name, int offset) {
        int location = GLES20.glGetAttribLocation(program, name);
        vertices.position(offset);
        GLES20.glEnableVertexAttribArray(location);
        GLES20.glVertexAttribPointer(location, 2, GLES20.GL_FLOAT, false, 16, vertices);
    }

    private static int shader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        check(ok[0] != 0, "shader: " + GLES20.glGetShaderInfoLog(shader));
        return shader;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what);
    }
}
