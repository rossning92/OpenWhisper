package com.ross.speechtotext;

import android.annotation.TargetApi;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;

@TargetApi(29)
final class OpusAudio implements AutoCloseable {
    private static final long TIMEOUT_US = 10_000;

    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final File file;
    private final int sampleRate;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private long inputBytes;
    private int track = -1;
    private boolean outputDone;

    OpusAudio(int sampleRate, File file) throws IOException {
        this.sampleRate = sampleRate;
        this.file = file;
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 32_000);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG);
        } catch (IOException | RuntimeException error) {
            codec.release();
            throw error;
        }
    }

    void write(byte[] pcm) throws IOException {
        int offset = 0;
        while (offset < pcm.length) {
            int index = inputBuffer();
            ByteBuffer input = codec.getInputBuffer(index);
            input.clear();
            int count = Math.min(input.remaining(), pcm.length - offset) & ~1;
            input.put(pcm, offset, count);
            codec.queueInputBuffer(index, 0, count, timestamp(), 0);
            inputBytes += count;
            offset += count;
            while (drain(0)) { }
        }
    }

    void finish() throws IOException {
        codec.queueInputBuffer(inputBuffer(), 0, 0, timestamp(), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        long lastProgress = SystemClock.elapsedRealtime();
        while (!outputDone) {
            if (drain(TIMEOUT_US)) lastProgress = SystemClock.elapsedRealtime();
            checkProgress(lastProgress);
        }
        muxer.stop();
        finishOgg(file);
    }

    private int inputBuffer() throws IOException {
        long lastProgress = SystemClock.elapsedRealtime();
        while (true) {
            int index = codec.dequeueInputBuffer(TIMEOUT_US);
            if (index >= 0) return index;
            if (drain(0)) lastProgress = SystemClock.elapsedRealtime();
            checkProgress(lastProgress);
        }
    }

    private long timestamp() {
        return inputBytes / 2 * 1_000_000 / sampleRate;
    }

    private static void checkProgress(long lastProgress) throws IOException {
        if (SystemClock.elapsedRealtime() - lastProgress > 5000) {
            throw new IOException("Opus encoding stalled");
        }
    }

    private boolean drain(long timeoutUs) {
        int index = codec.dequeueOutputBuffer(info, timeoutUs);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            track = muxer.addTrack(codec.getOutputFormat());
            muxer.start();
        } else if (index >= 0) {
            try {
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    muxer.writeSampleData(track, codec.getOutputBuffer(index), info);
                }
                outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        } else {
            return false;
        }
        return true;
    }

    @Override public void close() {
        try {
            muxer.release();
        } finally {
            codec.release();
        }
    }

    // Android's Ogg muxer can write packet start times as granule positions
    // and omit the end-of-stream flag, which strict Ogg readers reject.
    private static void finishOgg(File file) throws IOException {
        byte[] data = Files.readAllBytes(file.toPath());
        ByteBuffer pages = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int offset = 0;
        int page = 0;
        long timestampOffset = 0;
        while (offset < data.length) {
            if (data.length - offset < 27 || pages.getInt(offset) != 0x5367674f) {
                throw new IOException("Invalid Ogg page");
            }
            int segments = data[offset + 26] & 255;
            int payload = offset + 27 + segments;
            if (payload > data.length) throw new IOException("Invalid Ogg segments");
            int end = payload;
            for (int i = 0; i < segments; i++) end += data[offset + 27 + i] & 255;
            if (end > data.length) throw new IOException("Invalid Ogg payload");
            long granule = pages.getLong(offset + 6);
            if (page == 2 && granule == 0 && end > payload) {
                timestampOffset = packetSamples(data, payload, end);
            }
            if (page >= 2 && granule >= 0) {
                pages.putLong(offset + 6, granule + timestampOffset);
            }
            if (end == data.length) data[offset + 5] |= 4;
            pages.putInt(offset + 22, 0);
            int crc = 0;
            for (int i = offset; i < end; i++) {
                crc ^= (data[i] & 255) << 24;
                for (int bit = 0; bit < 8; bit++) {
                    crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
                }
            }
            pages.putInt(offset + 22, crc);
            offset = end;
            page++;
        }
        if (page < 3) throw new IOException("Missing Ogg audio");
        Files.write(file.toPath(), data);
    }

    // RFC 6716 TOC frame durations, expressed in Ogg's 48 kHz sample units.
    private static int packetSamples(byte[] data, int offset, int end) throws IOException {
        int toc = data[offset] & 255;
        int config = toc >> 3;
        int samples;
        if (config >= 16) samples = 120 << (config & 3);
        else if (config >= 12) samples = 480 << (config & 1);
        else if ((config & 3) == 3) samples = 2880;
        else samples = 480 << (config & 3);
        int frames = toc & 3;
        if (frames == 0) return samples;
        if (frames != 3) return samples * 2;
        if (offset + 1 >= end) throw new IOException("Invalid Opus packet");
        return samples * (data[offset + 1] & 63);
    }

}
