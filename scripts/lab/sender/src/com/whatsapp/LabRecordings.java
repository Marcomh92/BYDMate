package com.whatsapp;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Writes Ogg Opus recordings where WhatsApp keeps them: one folder per week, mono, 16 kHz. */
final class LabRecordings {
    private static final int RATE = 16_000;
    private static final int BIT_RATE = 24_000;
    private static final long WAIT_US = 10_000;
    private static int nextNumber = 1;

    private LabRecordings() {
    }

    static File folder(Context context) {
        return new File(context.getExternalMediaDirs()[0], "WhatsApp/Media/WhatsApp Voice Notes");
    }

    static synchronized void create(Context context, int seconds) throws IOException {
        Date now = new Date();
        File week = new File(folder(context), new SimpleDateFormat("YYYYww", Locale.GERMANY).format(now));
        week.mkdirs();
        String day = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(now);
        File file = new File(week, String.format(Locale.ROOT, "PTT-%s-WA%04d.opus", day, nextNumber++));
        encode(file, seconds);
        Log.i(LabChats.TAG, "LAB recording name=" + file.getName() + " bytes=" + file.length() + " seconds=" + seconds);
    }

    /** Encodes a tone that changes every half second. */
    private static void encode(File file, int seconds) throws IOException {
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaMuxer muxer = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long total = (long) RATE * seconds;
            long written = 0;
            int track = -1;
            boolean isInputDone = false;
            while (true) {
                int in = isInputDone ? -1 : codec.dequeueInputBuffer(WAIT_US);
                if (in >= 0) {
                    ByteBuffer buffer = codec.getInputBuffer(in).order(ByteOrder.LITTLE_ENDIAN);
                    long timeUs = written * 1_000_000L / RATE;
                    int count = (int) Math.min(buffer.remaining() / 2, total - written);
                    for (int i = 0; i < count; i++, written++) {
                        double tone = 300 + 100 * ((written * 2 / RATE) % 4);
                        buffer.putShort((short) (9_000 * Math.sin(2 * Math.PI * tone * written / RATE)));
                    }
                    isInputDone = count == 0;
                    codec.queueInputBuffer(in, 0, count * 2, timeUs,
                        isInputDone ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                }
                int out = codec.dequeueOutputBuffer(info, WAIT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                } else if (out >= 0) {
                    boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!isConfig && info.size > 0) {
                        muxer.writeSampleData(track, codec.getOutputBuffer(out), info);
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
            muxer.stop();
        } finally {
            codec.release();
            muxer.release();
        }
    }
}
