// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The logs, for a problem's report: one ZIP archive, shared with what the user picks (the
 * settings' "share the logs", SettingsActivity), through LogProvider. In it: this device and
 * app (SettingsActivity.device), what files/ holds, ikernel's log and those of the GPU's host
 * and the firmware's preparation, the debugging files beside them, this app's logcat and iOS's
 * crash reports. A log is its last LOG_TAIL bytes: ikernel's grows for as long as iOS runs.
 */
final class LogShare {
    private static final long LOG_TAIL = 16L << 20, LOGCAT_TAIL = 4L << 20, CRASH_TAIL = 1L << 20;
    private static final int CRASH_REPORTS = 30;
    private static final String[] LOGS = {"ikernel.log", "gpu-host.log", "gpu-probe.log", "fwprep.log", "fwprep-job.log", "fwprep-registry.log",
            // The camera's own two: what the phone's Camera2 named as lenses, and what fwprep
            // made of them (the D27 profile's devices, in its log).
            "camera-capabilities.json", "fwprep-camera.log"};
    /**
     * The same logs as .txt, in an archive of their own: a chat, a mail client or a bug form
     * takes a .txt far more readily than a .log (a phone's file picker greys it out, and a
     * report needs it renamed first), and the name is what those look at. The same run is in
     * both archives of a share: the .log one for a developer, the .txt one for a report.
     */
    private static final String[] SETTINGS = {"ikernel.args", "ikernel.run", "gpu-host.args"};
    private static final String[] CRASH_DIRS = {
        "root/private/var/mobile/Library/Logs/CrashReporter", "root/private/var/root/Library/Logs/CrashReporter",
    };

    private LogShare() {}

    /** Writes the archive (on a thread of the caller's: it reads megabytes) and returns it. */
    static File collect(Context c) throws IOException {
        return collect(c, false);
    }

    /**
     * The archive, with its files named as .txt or as they are: what a report or a chat can
     * take is the .txt one, and the .log one is for a reader who wants the logs as the app
     * writes them. Only the names differ; the bytes are the files'.
     */
    static File collect(Context c, boolean txt) throws IOException {
        return archive(LogProvider.dir(c), txt, out -> {
            File home = Kernel.home(c);
            text(out, "device.txt", "Collected " + new Date() + "\n\n" + SettingsActivity.device(c)
                    + "- Saved IPv4 default route: " + NetworkSummary.ipv4(new File(home, "network-v4"))
                    + "\n\n" + listing(home));
            for (String name : LOGS) tail(out, named(name, txt), new File(home, name), LOG_TAIL);
            for (String name : SETTINGS) tail(out, named(name, txt), new File(home, name), LOG_TAIL);
            logcat(out, home, txt);
            for (String d : CRASH_DIRS) crashReports(out, new File(home, d), txt);
        });
    }

    interface Contents {
        void write(ZipOutputStream out) throws IOException;
    }

    private static File lastLogs, lastTxt;  // break ties on filesystems with coarse modification times

    // A recipient may still be opening the previous URI. Serialize collectors across
    // activity recreations, never reuse a name and rotate only after a successful close.
    // Each of the two archives of a share (the .txt one and the .log one) rotates by its
    // own name, so one of a pair is never taken for the other's older archive.
    static synchronized File archive(File dir, boolean txt, Contents contents) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File zip = File.createTempFile("idroid-logs-" + stamp + (txt ? "-txt" : "") + "-", ".zip", dir);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
            contents.write(out);
        } catch (IOException | RuntimeException e) {
            zip.delete();
            throw e;
        }
        File last = txt ? lastTxt : lastLogs;
        File previous = null;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            String name = f.getName();
            if (f.equals(zip) || !name.startsWith("idroid-logs-") || !name.endsWith(".zip")) continue;
            if (name.contains("-txt-") != txt) continue;
            if (previous == null || f.equals(last)
                    || (!previous.equals(last) && f.lastModified() > previous.lastModified())) {
                if (previous != null) previous.delete();
                previous = f;
            } else {
                f.delete();
            }
        }
        if (txt) lastTxt = zip; else lastLogs = zip;
        return zip;
    }

    /** A log's name in the archive: as it is, or with a .txt where a report can take it. */
    private static String named(String name, boolean txt) {
        if (!txt) return name;
        int dot = name.lastIndexOf('.');
        return (dot < 0 ? name : name.substring(0, dot)) + ".txt";
    }

    static void shareSummary(Activity a, String text) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, text);
        a.startActivity(Intent.createChooser(send, a.getString(R.string.exit_title)));
    }

    /** The share sheet, for an archive collect made. */
    static void share(Activity a, File zip) {
        android.net.Uri uri = LogProvider.uri(a, zip);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, zip.getName())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(zip.getName(), uri));  // the grant reaches the chooser's pick
        shareChooser(a, send);
    }

    /**
     * The share sheet for two archives of one collection: the .txt one first (a report, a chat),
     * the logs as they are in the other. Both go in one share, so picking a target sends both.
     */
    static void share(Activity a, File logs, File txt) {
        android.net.Uri logsUri = LogProvider.uri(a, logs);
        android.net.Uri txtUri = LogProvider.uri(a, txt);
        Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("application/zip")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM,
                        new java.util.ArrayList<>(Arrays.asList(txtUri, logsUri)))
                .putExtra(Intent.EXTRA_SUBJECT, txt.getName())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // The grants reach the chooser's pick: both URIs, or only one arrives.
        send.setClipData(new ClipData(txt.getName(), new String[]{"application/zip"},
                new ClipData.Item(txtUri)));
        ClipData clip = send.getClipData();
        clip.addItem(new ClipData.Item(logsUri));
        send.setClipData(clip);
        shareChooser(a, send);
    }

    private static void shareChooser(Activity a, Intent send) {
        Intent chooser = Intent.createChooser(send, a.getString(R.string.settings_logs));
        // Not to iOS: InstallActivity takes ZIP files too.
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new android.content.ComponentName[] {new android.content.ComponentName(a, InstallActivity.class)});
        a.startActivity(chooser);
    }

    /**
     * What files/ holds, one level down: which debugging files are there, how big things are,
     * and when each file was last written. A log is not always this boot's: gpu-probe.log is
     * written by the first-run guide alone, so after an update it is still the older version's.
     */
    private static String listing(File home) {
        StringBuilder s = new StringBuilder("files/:\n");
        File[] files = home.listFiles();
        if (files == null) return s.append("  (cannot list)\n").toString();
        Arrays.sort(files);
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        for (File f : files)
            s.append("  ").append(f.getName()).append(f.isDirectory() ? "/"
                    : "  " + f.length() + " bytes  " + time.format(new Date(f.lastModified()))).append('\n');
        return s.toString();
    }

    private static void text(ZipOutputStream out, String name, String text) throws IOException {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes("UTF-8"));
        out.closeEntry();
    }

    /** A file's last bytes, with a line that says what was left out. */
    static void tail(ZipOutputStream out, String name, File f, long max) throws IOException {
        if (!f.isFile()) return;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - max);
            out.putNextEntry(new ZipEntry(name));
            if (from > 0) out.write(("[the first " + from + " of " + len + " bytes are left out]\n").getBytes("UTF-8"));
            // A boot can truncate the file and a running guest can keep appending.
            // Stop at EOF or the original end. Include the preceding byte in the scan
            // so a line starting exactly at the limit is kept.
            boolean skip = from > 0;
            long start = skip ? from - 1 : from;
            r.seek(start);
            byte[] buf = new byte[64 << 10];
            for (long left = len - start; left > 0; ) {
                int n = r.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                left -= n;
                int i = 0;
                while (skip && i < n) skip = buf[i++] != '\n';
                if (i < n) out.write(buf, i, n - i);
            }
            out.closeEntry();
        } catch (IOException e) {
            out.closeEntry();  // (one unreadable file does not spoil the rest)
        }
    }

    /**
     * This app's own log lines (an app reads no one else's), the last LOGCAT_TAIL bytes of them.
     * In an archive named for a report, iOS's own reports are in the same stream: a crash of an
     * app under iOS says nothing in this app's logcat, and a report of it is what the guest
     * wrote (ikernel's "guest ... crashed", which the settings' crash list reads too).
     */
    private static void logcat(ZipOutputStream out, File home, boolean txt) throws IOException {
        Process p;
        try {
            p = new ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start();
        } catch (IOException e) {
            text(out, "logcat.txt", "logcat did not start: " + e + "\n");
            return;
        }
        // Read it all, keeping the end: a ring of LOGCAT_TAIL bytes.
        byte[] ring = new byte[(int) LOGCAT_TAIL];
        long total = 0;
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; total += n)
                for (int i = 0; i < n; ) {
                    int at = (int) ((total + i) % ring.length), k = Math.min(n - i, ring.length - at);
                    System.arraycopy(buf, i, ring, at, k);
                    i += k;
                }
        } finally {
            p.destroy();
        }
        if (txt) crashLines(out, home);
        out.putNextEntry(new ZipEntry("logcat.txt"));
        if (total <= ring.length) out.write(ring, 0, (int) total);
        else {
            int at = (int) (total % ring.length);
            out.write(ring, at, ring.length - at);
            out.write(ring, 0, at);
        }
        out.closeEntry();
    }

    /**
     * ikernel's lines about apps that crashed or were killed, out of its log: what iOS itself
     * wrote about a crash, beside this app's logcat. The tail of the log that was read for the
     * archive, so the whole of ikernel's log is not read twice.
     *
     * <p>A crash is the line that names it and the dump under it (the guest's frames, its
     * kqueue's knotes): 60 lines after it are kept as they come. A guest whose process ended on
     * a signal of its own (`guest process ends on signal N`) is kept too, one line — it is what
     * a kill looks like from here.
     */
    private static void crashLines(ZipOutputStream out, File home) throws IOException {
        File log = new File(home, "ikernel.log");
        if (!log.isFile()) return;
        java.util.regex.Pattern crash = java.util.regex.Pattern.compile(
                "ikernel: guest (?:(?:fault|breakpoint|illegal instruction) \\(|process ends on signal )");
        // The lines are copied as bytes, not through a Reader and a Writer: a crash's message
        // can hold a path of any script, and the log's UTF-8 must reach the archive unchanged.
        long max = 8L << 20;
        byte[] tail = new byte[(int) Math.min(log.length(), max)];
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            long from = Math.max(0, log.length() - max);
            r.seek(from);
            int at = 0;
            for (int n; at < tail.length && (n = r.read(tail, at, tail.length - at)) > 0; ) at += n;
            if (at < tail.length) tail = Arrays.copyOf(tail, at);
        } catch (IOException e) {
            tail = new byte[0];
        }
        out.putNextEntry(new ZipEntry("crashes.txt"));
        int start = 0;
        if (tail.length > 0) while (start < tail.length && tail[start] != '\n') ++start;  // a whole first line
        int after = 0;
        for (int i = start; i < tail.length; ) {
            int end;
            for (end = i; end < tail.length && tail[end] != '\n'; ) ++end;
            if (crash.matcher(new String(tail, i, end - i, java.nio.charset.StandardCharsets.UTF_8)).find())
                after = 60;
            if (after > 0) {
                out.write(tail, i, Math.min(end + 1, tail.length) - i);
                --after;
            }
            i = end + 1;
        }
        out.closeEntry();
    }

    /** The newest of iOS's crash reports in a directory. */
    private static void crashReports(ZipOutputStream out, File dir, boolean txt) throws IOException {
        File[] files = dir.listFiles(File::isFile);
        if (files == null || files.length == 0) return;
        Arrays.sort(files, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
        String prefix = "crash/" + dir.getParentFile().getParentFile().getParentFile().getName() + "/";  // mobile/, root/
        for (int i = 0; i < Math.min(files.length, CRASH_REPORTS); i++)
            tail(out, prefix + named(files[i].getName(), txt), files[i], CRASH_TAIL);
    }
}
