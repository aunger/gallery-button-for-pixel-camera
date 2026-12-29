package probe.observer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.util.Collection;
import java.util.List;

/** Plays the part of GB4PC: logs everything an unprivileged app sees of another app's video. */
public class O extends Service {
    private static final String TAG = "PROBE";
    private Handler h;
    private Uri tracked;
    private String path;
    private int polls;
    private String last = "";
    private final Runnable pollTask = this::poll;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("c", "c", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "c").setSmallIcon(android.R.drawable.ic_menu_camera).build());
        HandlerThread t = new HandlerThread("observer");
        t.start();
        h = new Handler(t.getLooper());
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true,
            new ContentObserver(h) {
                @Override public void onChange(boolean self, Collection<Uri> uris, int f) {
                    Log.i(TAG, "OBSERVER change flags=" + names(f) + " uris=" + uris);
                    for (Uri u : uris) {
                        boolean insert = (f & 4) != 0;
                        if (insert && u.getPath().contains("/video/media/") && !u.equals(tracked)) track(u);
                    }
                }
            });
        AudioManager am = getSystemService(AudioManager.class);
        am.registerAudioRecordingCallback(new AudioManager.AudioRecordingCallback() {
            @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> l) {
                StringBuilder b = new StringBuilder();
                for (AudioRecordingConfiguration c : l) {
                    b.append(" source=").append(c.getClientAudioSource()).append(" silenced=").append(c.isClientSilenced());
                }
                Log.i(TAG, "OBSERVER mic active=" + l.size() + b);
            }
        }, h);
        Log.i(TAG, "OBSERVER ready");
        return START_NOT_STICKY;
    }

    private static String names(int f) {
        return ((f & 4) != 0 ? "INSERT " : "") + ((f & 8) != 0 ? "UPDATE " : "") + ((f & 16) != 0 ? "DELETE " : "") + f;
    }

    private void track(Uri u) {
        tracked = u;
        path = null;
        polls = 0;
        last = "";
        try (ParcelFileDescriptor p = getContentResolver().openFileDescriptor(u, "r")) {
            Log.i(TAG, "OBSERVER open pending OK size=" + p.getStatSize());
        } catch (Exception e) {
            Log.i(TAG, "OBSERVER open pending REFUSED " + e);
        }
        h.removeCallbacks(pollTask);
        h.post(pollTask);
    }

    private void poll() {
        String row;
        try (Cursor c = getContentResolver().query(tracked, new String[] {
                "_data", "_size", "is_pending", "owner_package_name", "_display_name", "duration"}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                path = c.getString(0);
                row = "size=" + c.getString(1) + " pending=" + c.getString(2) + " owner=" + c.getString(3)
                    + " name=" + c.getString(4) + " duration=" + c.getString(5);
            } else {
                row = "none";
            }
        } catch (Exception e) {
            row = "REFUSED " + e;
        }
        String line = "row[" + row + "] plainStat[" + stat(path) + "] caseVariantStat[" + stat(variant(path, polls)) + "]";
        if (!line.equals(last)) Log.i(TAG, "OBSERVER poll#" + polls + " " + line);
        last = line;
        if (polls++ < 400) h.postDelayed(pollTask, 500);
    }

    /** Shared storage ignores case, so a new spelling of the name forces a fresh lookup. */
    private static String variant(String p, int n) {
        if (p == null) return null;
        File f = new File(p);
        StringBuilder b = new StringBuilder(f.getName());
        int bit = n + 1;
        for (int i = 0; i < b.length() && bit != 0; i++) {
            char c = b.charAt(i);
            if (!Character.isLetter(c)) continue;
            if ((bit & 1) != 0) b.setCharAt(i, Character.isUpperCase(c) ? Character.toLowerCase(c) : Character.toUpperCase(c));
            bit >>= 1;
        }
        return new File(f.getParentFile(), b.toString()).getPath();
    }

    private static String stat(String p) {
        if (p == null) return "no path";
        try {
            StructStat s = Os.stat(p);
            return "size=" + s.st_size + " blocks=" + s.st_blocks;
        } catch (Exception e) {
            return "REFUSED " + e.getMessage();
        }
    }
}
