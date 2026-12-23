package com.virtualcamera.broker;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.view.Surface;
import java.io.IOException;

/** Pull-style decoder: the player asks for the next frame and decides whether to show it. */
final class VideoDecoder {
    /** What the panel needs to know about a file, read without decoding it. */
    static final class Info {
        String path;
        long durationUs;
        int width;
        int height;
    }

    private final MediaExtractor extractor = new MediaExtractor();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private boolean inputDone;
    private boolean outputDone;
    private int pending = -1;

    static Info inspect(String path) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(path);
            MediaFormat format = extractor.getTrackFormat(videoTrack(extractor));
            Info info = new Info();
            info.path = path;
            info.durationUs = format.containsKey("durationUs") ? format.getLong("durationUs") : 0;
            int rotation = format.containsKey("rotation-degrees")
                    ? format.getInteger("rotation-degrees") : 0;
            boolean turned = rotation % 180 != 0;
            info.width = format.getInteger(turned ? "height" : "width");
            info.height = format.getInteger(turned ? "width" : "height");
            return info;
        } finally {
            extractor.release();
        }
    }

    private static int videoTrack(MediaExtractor extractor) throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            if (extractor.getTrackFormat(i).getString("mime").startsWith("video/")) return i;
        }
        throw new IOException("El archivo no tiene video");
    }

    void open(String path, Surface output) throws IOException {
        extractor.setDataSource(path);
        int track = videoTrack(extractor);
        extractor.selectTrack(track);
        MediaFormat format = extractor.getTrackFormat(track);
        codec = MediaCodec.createDecoderByType(format.getString("mime"));
        codec.configure(format, output, null, 0);
        codec.start();
    }

    void seek(long timeUs) {
        pending = -1;
        codec.flush();
        extractor.seekTo(timeUs, 0); // SEEK_TO_PREVIOUS_SYNC
        inputDone = false;
        outputDone = false;
    }

    /** Returns true when a decoded frame is waiting; see {@link #timeUs()}. */
    boolean poll(long timeoutUs) {
        while (!inputDone) {
            int index = codec.dequeueInputBuffer(0);
            if (index < 0) break;
            int size = extractor.readSampleData(codec.getInputBuffer(index), 0);
            if (size < 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                inputDone = true;
            } else {
                codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
                extractor.advance();
            }
        }
        if (pending >= 0) return true;
        if (outputDone) return false;
        int index = codec.dequeueOutputBuffer(info, timeoutUs);
        if (index < 0) return false;
        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
        if (info.size == 0) {
            codec.releaseOutputBuffer(index, false);
            return false;
        }
        pending = index;
        return true;
    }

    long timeUs() {
        return info.presentationTimeUs;
    }

    boolean ended() {
        return outputDone && pending < 0;
    }

    void release(boolean show) {
        int index = pending;
        pending = -1;
        codec.releaseOutputBuffer(index, show);
    }

    void close() {
        if (codec != null) codec.release();
        extractor.release();
    }
}
