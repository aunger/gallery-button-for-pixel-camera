package probe.writer;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Canvas;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Surface;

/** Plays the part of a camera app: one command per intent, each logged as it completes. */
public class W extends Activity {
    private static final String TAG = "PROBE";
    private Handler worker;
    private Uri uri;
    private ParcelFileDescriptor fd;
    private MediaRecorder recorder;
    private Surface surface;
    private volatile boolean drawing;
    private long intervalMs;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        HandlerThread t = new HandlerThread("writer");
        t.start();
        worker = new Handler(t.getLooper());
        onNewIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        String cmd = intent.getStringExtra("cmd");
        if (cmd != null) worker.post(() -> run(cmd));
    }

    private void run(String cmd) {
        try {
            switch (cmd) {
                case "prepare": prepare(); break;
                case "ready-video": ready(true, 30); break;
                case "ready-timelapse": ready(false, 5); break;
                case "ready-slow-timelapse": ready(false, 0.25); break;
                case "start": start(); break;
                case "pause": recorder.pause(); break;
                case "resume": recorder.resume(); break;
                case "stop": stop(); break;
                default: throw new IllegalArgumentException(cmd);
            }
            Log.i(TAG, "WRITER " + cmd + " done uri=" + uri + " ownSize=" + (fd == null ? -1 : fd.getStatSize()));
        } catch (Exception e) {
            Log.i(TAG, "WRITER " + cmd + " FAILED " + e);
        }
    }

    private void prepare() throws Exception {
        ContentValues v = new ContentValues();
        v.put("_display_name", "_PXL_" + System.currentTimeMillis() + ".mp4");
        v.put("mime_type", "video/mp4");
        v.put("relative_path", "DCIM/Camera");
        v.put("is_pending", 1);
        uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        fd = getContentResolver().openFileDescriptor(uri, "rw");
    }

    /** Sets the recorder up on the pending file without starting it, as a camera may in preview. */
    private void ready(boolean audio, double captureFps) throws Exception {
        intervalMs = (long) (1000 / captureFps);
        recorder = new MediaRecorder();
        if (audio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        if (audio) recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        recorder.setVideoSize(640, 480);
        recorder.setVideoFrameRate(30);
        recorder.setVideoEncodingBitRate(2_000_000);
        if (!audio) recorder.setCaptureRate(captureFps);
        recorder.setOutputFile(fd.getFileDescriptor());
        recorder.prepare();
        surface = recorder.getSurface();
    }

    private void start() {
        recorder.start();
        drawing = true;
        new Thread(() -> {
            int i = 0;
            while (drawing) {
                try {
                    Canvas c = surface.lockCanvas(null);
                    c.drawColor(0xff000000 | (i++ * 7919));
                    surface.unlockCanvasAndPost(c);
                    Thread.sleep(intervalMs);
                } catch (Exception e) {
                    Log.i(TAG, "WRITER draw FAILED " + e);
                    return;
                }
            }
        }).start();
    }

    private void stop() throws Exception {
        drawing = false;
        Thread.sleep(300);
        recorder.stop();
        recorder.release();
        Log.i(TAG, "WRITER recorder stopped, row not yet published; ownSize=" + fd.getStatSize());
        fd.close();
        fd = null;
        ContentValues v = new ContentValues();
        v.put("is_pending", 0);
        getContentResolver().update(uri, v, null, null);
    }
}
