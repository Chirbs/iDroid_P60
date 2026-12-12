// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The iOS another copy of iDroid has set up: a build installed beside the project's own app
 * runs the root that is there already, rather than unpacking a second one (about 28 GB, and the
 * firmware again).
 *
 * <p>Both packages are installed with `android:sharedUserId` of the project's own app, so the
 * system gives them one user: each sees the other's directory as its own files, and
 * {@link #root} is the other one's directory with `root` under it. `run-as` is not part of
 * this: it answers only the `shell` and `root` users, never an app
 * (system/core/run-as/run-as.cpp).
 *
 * <p>A shared user is one installed package set: both are signed with one key, and installing
 * either over the other, or removing one, removes them both (with the iOS). It is a way to run
 * a build of the project's own code beside a release made with the same key.
 *
 * <p>One iOS, one system at a time: both copies see the same Data volume and Home Screen.
 */
final class SharedRoot {
    private static final String TAG = "iDroid";
    /** Beside the root: the file that says a root is set up (FirmwareInstall, scripts/demo.sh). */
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
     * False, and nothing written, where `root` names none.
     */
    static boolean configure(Context c, File root) {
        if (root == null || !new File(root, MARK).isFile()) return false;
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

    /**
     * The roots of the copies of iDroid this one may read: the data directories of the other
     * packages installed with this app's user id (a shared user id is one user: the system gives
     * them the same uid, and one of them asks the system for the other's directory). One that
     * has no root yet is left out, and one whose directory the system does not open to this
     * app, which is what a package installed with a user id of its own gets.
     */
    static java.util.List<File> others(Context c) {
        java.util.List<File> found = new java.util.ArrayList<>();
        int uid = c.getApplicationInfo().uid;
        for (android.content.pm.PackageInfo pi : c.getPackageManager().getInstalledPackages(0)) {
            if (pi.packageName.equals(c.getPackageName())) continue;
            if (pi.applicationInfo == null || pi.applicationInfo.uid != uid) continue;
            try {
                // getDataDir is API 24's; minSdk is 26, so with the SDK's jar it is there.
                File dir = c.createPackageContext(pi.packageName, 0).getDataDir();
                File root = dir == null ? null : new File(dir, "root");
                if (root != null && new File(root, MARK).isFile()) found.add(root);
            } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                // Gone between the list and this: nothing to offer from it.
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot open the data of " + pi.packageName + ": " + e);
            }
        }
        return found;
    }
}
