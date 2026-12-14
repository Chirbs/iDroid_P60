// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

final class BootDiagnostics {
    private Runnable refresh;
    private android.view.View anchor;

    /**
     * What the GPU's host refused, its log's tail: read once a dialog's tick, on a thread of its
     * own, so that the dialog's thread never waits on a log of megabytes. "read" is the time it
     * was read for, 0 before the first read; a log written since then is read again.
     */
    private volatile String refusalsText = "";
    private volatile long readAt;

    void pause() {
        if (anchor != null) anchor.removeCallbacks(refresh);
    }

    void resume() {
        pause();
        if (refresh != null) refresh.run();
    }

    void show(Activity a) {
        pause();
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle(R.string.diag_title)
                .setMessage("").setPositiveButton(android.R.string.ok, null).show();
        android.view.View view = dialog.getWindow().getDecorView();
        Runnable tick = new Runnable() {
            public void run() {
                if (!dialog.isShowing() || a.isDestroyed() || a.isFinishing()) return;
                dialog.setMessage(summary(a, refusalsText));
                refreshRefusals(a);
                view.postDelayed(this, 1000);
            }
        };
        dialog.setOnDismissListener(d -> {
            view.removeCallbacks(tick);
            if (refresh == tick) {
                refresh = null;
                anchor = null;
            }
        });
        anchor = view;
        refresh = tick;
        refusalsText = a.getString(R.string.diag_nolog);  // until the log's first read
        tick.run();
    }

    private static String seconds(long stamp, long base) {
        return stamp < 0 ? "—" : String.format("%.1f s", Math.max(0, stamp - base) / 1000.0);
    }

    private static String summary(Activity a, String refused) {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        a.getSystemService(ActivityManager.class).getMemoryInfo(m);
        String heat = "—";
        if (Build.VERSION.SDK_INT >= 29) {
            int status = a.getSystemService(PowerManager.class).getCurrentThermalStatus();
            String[] levels = a.getResources().getStringArray(R.array.diag_heat);
            if (status >= 0 && status < levels.length) heat = levels[status];
        }
        String host = a.getString(R.string.diag_host, m.availMem >> 20, m.totalMem >> 20, heat);
        BootStats b = Kernel.stats;
        String boot = a.getString(R.string.diag_none);
        if (b != null) synchronized (b) {
            long now = SystemClock.elapsedRealtime();
            boot = a.getString(R.string.diag_boot,
                    b.ended() ? a.getString(R.string.diag_ended) : seconds(now, b.start),
                    seconds(b.launched, b.start), seconds(b.connected, b.start),
                    seconds(b.first, b.start), seconds(b.ready, b.start),
                    b.last < 0 ? "—" : seconds(now, b.last),
                    b.fps < 0 ? "—" : Long.toString(b.fps),
                    b.sampled < 0 ? "—" : seconds(now, b.sampled),
                    b.launched < 0 ? "—" : b.serviceGpu ? a.getString(R.string.diag_service_gpu)
                            : b.gpu ? "GPU" : "CPU");
        }
        return boot + "\n\n" + host + "\n\n" + refused;
    }

    /** Reads the log's refusals again where it has been written since the last read. */
    private void refreshRefusals(Activity a) {
        java.io.File log = new java.io.File(Kernel.home(a), "gpu-host.log");
        if (readAt != 0 && log.lastModified() <= readAt) return;
        final long asked = System.currentTimeMillis();
        final android.content.Context app = a.getApplicationContext();
        new Thread(() -> {
            String text = refusals(app, log);
            refusalsText = text;
            readAt = asked;
        }, "gpu refusals").start();
    }

    /**
     * What the GPU's host refused this boot, from the end of files/gpu-host.log: a pipeline it
     * would not make is what leaves an app blank (Safari's page white or black, WebKit's GPU
     * process aborting on it), and the whole log is megabytes a report need not carry. Read on a
     * thread of its own (`refreshRefusals`), its last 256 KiB only.
     */
    private static String refusals(android.content.Context a, java.io.File log) {
        if (!log.isFile()) return a.getString(R.string.diag_nolog);
        java.util.List<String> kept = new java.util.ArrayList<>();
        int total = 0;
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(log, "r")) {
            long len = r.length(), from = Math.max(0, len - 256 * 1024);
            r.seek(from);
            if (from > 0) r.readLine();  // from a line's start
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.contains("refused") && !line.contains("abort")) continue;
                total++;
                if (kept.size() == 8) kept.remove(0);  // the last eight: what the crash left behind
                kept.add(line.trim());
            }
        } catch (java.io.IOException e) {
            return a.getString(R.string.diag_nolog);
        }
        if (total == 0) return a.getString(R.string.diag_quiet);
        StringBuilder s = new StringBuilder();
        for (String line : kept) s.append(line.length() > 200 ? line.substring(0, 200) + "…" : line).append('\n');
        return a.getString(R.string.diag_refused, kept.size(), total, s.toString().trim());
    }
}
