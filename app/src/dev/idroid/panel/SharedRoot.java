// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The root of another app's iDroid: a copy built beside the project's own reads the root that
 * is set up already, rather than unpacking a second iOS (about 28 GB, and the firmware again).
 *
 * <p>An app's files directory is private to it: another package is another user. The project's
 * own build is debuggable and its data directory is the user's own files, which `run-as` reads
 * and executes from without the app's identity; the copy writes the path in `files/ios-from`
 * (its own directory: {@link #configure}) and boots ikernel with `--root` there.
 *
 * <p>Read this way the root is one iOS, shared: both copies must not run at once, and
 * everything the guest keeps under the root (its Data volume, its Home Screen) is the same to
 * both. The copy's own `files/` holds what is the copy's: `ikernel.args`, `ikernel.log` and
 * `gpu-host.log`, the device's choice, and the launcher's settings.
 */
final class SharedRoot {
    private static final String TAG = "iDroid";
    /** Beside the root: the file that says a root is set up, and that `run-as` may read it. */
    private static final String MARK = "sbin/launchd";

    private SharedRoot() { }

    /** The pointer's file, in this app's own directory; absent when this app runs its own root. */
    private static File pointer(Context c) {
        return new File(c.getFilesDir(), "ios-from");
    }

    /**
     * The path in the pointer, or null where this app runs the root of its own directory.
     * A pointer that does not name a root goes unread and says so: a boot on it would end with
     * no system at all.
     */
    static File root(Context c) {
        File p = pointer(c);
        if (!p.isFile()) return null;
        String path;
        try {
            path = new String(Files.readAllBytes(p.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + p, e);
            return null;
        }
        if (path.isEmpty()) return null;
        File root = new File(path);
        if (!new File(root, MARK).isFile()) {
            Log.w(TAG, "the shared root is gone: " + path);
            return null;
        }
        return root;
    }

    /**
     * Points this copy at the root under `root` (a directory), for every boot from now on.
     * False, and nothing written, where `root` names none (as run-as confirmed it:
     * {@link #find}, which is what this app can see of another app's root).
     */
    static boolean configure(Context c, File root) {
        if (root == null) return false;
        File f = pointer(c);
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        try (java.io.FileWriter w = new java.io.FileWriter(f)) {
            w.write(root.getAbsolutePath() + "\n");
        } catch (IOException e) {
            Log.w(TAG, "cannot keep " + f, e);
            return false;
        }
        Log.i(TAG, "iOS from " + root);
        return true;
    }

    /** Stops sharing: the next boot is on this app's own root again. */
    static void forget(Context c) {
        pointer(c).delete();
    }

    /** A root another app has, found and checked. */
    static final class Root {
        final String pkg;
        final File dir, root;
        Root(String pkg, File dir, File root) { this.pkg = pkg; this.dir = dir; this.root = root; }
    }

    /**
     * The root the app `pkg` has installed, as `run-as` finds it: its data directory (the app's
     * user's own files, where run-as reads) and the root under it. Null where run-as cannot be
     * run, says nothing, or names no root: an app that is not installed, is not debuggable, or
     * has no iOS yet.
     */
    static Root find(String pkg) {
        // The app's data directory: run-as goes to it, and `pwd` prints it (/data/user/0 or
        // /data/data under the first user, another number's under a second).
        String dir = runAs(pkg, "pwd");
        if (dir == null) return null;
        dir = dir.trim();
        if (!dir.startsWith("/data/") || !dir.endsWith("/" + pkg)) return null;
        // The root inside it is not this app's to stat: that it is a root at all is that the
        // other app's own user sees the marker there.
        String marker = "root/" + MARK;
        String seen = runAs(pkg, "ls", marker);
        if (seen == null || !seen.trim().endsWith(marker)) return null;
        return new Root(pkg, new File(dir), new File(dir, "root"));
    }

    /**
     * Runs `run-as <pkg> <args>` and gives its output (its errors are joined to it). Null where
     * `run-as` cannot be started, or ends without success: a package that is not installed, is
     * not debuggable, or a phone whose system does not allow it.
     */
    private static String runAs(String pkg, String... args) {
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add("run-as");
        cmd.add(pkg);
        cmd.addAll(java.util.Arrays.asList(args));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = read(p.getInputStream());
            return p.waitFor() == 0 ? out : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
