package com.iptv.ultimatehub;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * يلتقط صوت التشغيل الداخلي للتطبيق (Android 10+) ويحوّله لمقاطع WAV كل ~6 ثوانٍ،
 * ثم يرسلها لواجهة الويب عبر window.__aiChunk(base64).
 */
public class AudioCaptureService extends Service {

    public static final String ACTION_START = "com.iptv.ultimatehub.CAPTURE_START";
    public static final String ACTION_STOP  = "com.iptv.ultimatehub.CAPTURE_STOP";
    public static final String EXTRA_CODE  = "result_code";
    public static final String EXTRA_DATA  = "result_data";

    private static final String TAG = "AudioCapture";
    private static final String CHANNEL_ID = "iptv_capture";
    private static final int NOTIF_ID = 7711;
    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_SECONDS = 6;

    public interface ChunkSink { void onChunk(String base64Wav); }

    private static volatile boolean running = false;
    private static volatile ChunkSink sink = null;

    public static boolean isRunning() { return running; }

    public static void setSink(ChunkSink s) { sink = s; }

    private MediaProjection projection;
    private AudioRecord record;
    private Thread worker;
    private final AtomicBoolean stopFlag = new AtomicBoolean(false);
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_STOP.equals(action)) {
            shutdown();
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            createChannel();
            startInForeground();
            int code = intent.getIntExtra(EXTRA_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            startCapture(code, data);
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("IPTV Ultimate Hub")
                .setContentText("جارٍ التقاط الصوت للترجمة الفورية")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed: " + t.getMessage());
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "التقاط الصوت", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) { }
    }

    private void startCapture(int resultCode, Intent data) {
        if (Build.VERSION.SDK_INT < 29) {
            Log.w(TAG, "Audio playback capture needs Android 10+");
            shutdown();
            return;
        }
        if (data == null || resultCode == 0) {
            shutdown();
            return;
        }
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) { shutdown(); return; }
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) { shutdown(); return; }

            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { shutdown(); }
            }, main);

            android.media.AudioPlaybackCaptureConfiguration cfg =
                    new android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();

            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();

            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = SAMPLE_RATE;

            record = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord not initialized");
                shutdown();
                return;
            }

            record.startRecording();
            running = true;
            stopFlag.set(false);

            final int chunkBytes = SAMPLE_RATE * CHUNK_SECONDS * 2; // mono 16-bit
            worker = new Thread(() -> {
                ByteArrayOutputStream buf = new ByteArrayOutputStream(chunkBytes + 1024);
                byte[] tmp = new byte[8192];
                while (!stopFlag.get()) {
                    int n;
                    try {
                        n = record.read(tmp, 0, tmp.length);
                    } catch (Throwable t) {
                        break;
                    }
                    if (n > 0) {
                        buf.write(tmp, 0, n);
                        if (buf.size() >= chunkBytes) {
                            byte[] pcm = buf.toByteArray();
                            buf.reset();
                            emit(pcm);
                        }
                    } else if (n < 0) {
                        break;
                    }
                }
            }, "audio-capture");
            worker.start();

        } catch (Throwable t) {
            Log.w(TAG, "capture failed: " + t.getMessage());
            shutdown();
        }
    }

    private void emit(byte[] pcm) {
        try {
            byte[] wav = wavFromPcm(pcm, SAMPLE_RATE, 1, 16);
            final String b64 = Base64.encodeToString(wav, Base64.NO_WRAP);
            ChunkSink s = sink;
            if (s != null) s.onChunk(b64);
        } catch (Throwable t) {
            Log.w(TAG, "emit failed: " + t.getMessage());
        }
    }

    private static byte[] wavFromPcm(byte[] pcm, int sampleRate, int channels, int bits) {
        int byteRate = sampleRate * channels * bits / 8;
        int dataLen = pcm.length;
        byte[] out = new byte[44 + dataLen];
        out[0] = 'R'; out[1] = 'I'; out[2] = 'F'; out[3] = 'F';
        writeInt(out, 4, 36 + dataLen);
        out[8] = 'W'; out[9] = 'A'; out[10] = 'V'; out[11] = 'E';
        out[12] = 'f'; out[13] = 'm'; out[14] = 't'; out[15] = ' ';
        writeInt(out, 16, 16);
        out[20] = 1; out[21] = 0;              // PCM
        out[22] = (byte) channels; out[23] = 0;
        writeInt(out, 24, sampleRate);
        writeInt(out, 28, byteRate);
        out[32] = (byte) (channels * bits / 8); out[33] = 0;
        out[34] = (byte) bits; out[35] = 0;
        out[36] = 'd'; out[37] = 'a'; out[38] = 't'; out[39] = 'a';
        writeInt(out, 40, dataLen);
        System.arraycopy(pcm, 0, out, 44, dataLen);
        return out;
    }

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >> 8) & 0xff);
        b[off + 2] = (byte) ((v >> 16) & 0xff);
        b[off + 3] = (byte) ((v >> 24) & 0xff);
    }

    private void shutdown() {
        stopFlag.set(true);
        running = false;
        try {
            if (record != null) {
                try { record.stop(); } catch (Throwable ignored) { }
                try { record.release(); } catch (Throwable ignored) { }
                record = null;
            }
        } catch (Throwable ignored) { }
        try {
            if (projection != null) {
                projection.stop();
                projection = null;
            }
        } catch (Throwable ignored) { }
        Thread w = worker;
        worker = null;
        if (w != null) w.interrupt();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) { }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopFlag.set(true);
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
