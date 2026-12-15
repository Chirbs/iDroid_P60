// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /**
         * The guest's lens for this connection: {@link CameraLink#BACK},
         * {@link CameraLink#ULTRA_WIDE_LENS}, {@link CameraLink#TELE}, or
         * {@link CameraLink#FRONT}.
         */
        final int lens;
        /**
         * The connection's two ends, made once from its descriptor: a {@code FileInputStream} and
         * a {@code FileOutputStream} are this app's own code, while {@code LocalSocket}'s streams
         * are JNI calls of the framework ({@code LocalSocketImpl.read_native} /
         * {@code write_native}). An exception across that boundary — a guest that went away, its
         * end reset — does not arrive as an exception: the app is debuggable (for {@code run-as}),
         * so ART runs it under CheckJNI, which aborts the whole process instead. That was the
         * camera's crash, and why no catch of ours ever saw it.
         */
        final OutputStream out;
        final java.io.FileDescriptor in;  // read through a stream of its own (readCapture)
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        Size sentPreview, sentStill;
        Client(LocalSocket socket, OutputStream out, java.io.FileDescriptor in, int lens) {
            this.socket = socket;
            this.out = out;
            this.in = in;
            this.front = lens == FRONT;
            this.lens = lens;
        }

        /** The whole frame, as the daemon's graph takes it: it reads a frame's bytes in order. */
        void write(byte[] frame) throws IOException {
            out.write(frame);
            out.flush();
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private volatile boolean closed;
    private volatile boolean paused;
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    /** The name the guest's telephoto lens has there. */
    static final String TELEPHOTO = "Back Telephoto Camera";
    /**
     * The lenses the guest asks for, by the byte its open of the kernel's camera device sends
     * (fwprep's iDroidStream): the back camera, the back camera at its widest zoom (the
     * ultra wide lens where Camera2 reaches it, else the smallest zoom), and the back camera at
     * its longest (the telephoto lens where Camera2 reaches it). 7 is the front camera.
     */
    static final int BACK = 5, ULTRA_WIDE_LENS = 6, FRONT = 7, TELE = 8;
    private int copyRotation;
    /** What this connection has sent: frames and bytes, and when it last said so. */
    private volatile long frames, bytes, framesSaid;
    /** When the camera last delivered a frame to a reader (0 before the first). */
    private volatile long stillsSaid;

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        java.io.FileDescriptor in = null;
        OutputStream out = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            // Both ends are this app's own streams over the connection's descriptor — never
            // LocalSocket's, whose streams are JNI (see Client). The peer's credentials are the
            // socket's; the 5 s a guest that never said which camera gets is the read's own.
            in = dup(socket.getFileDescriptor());
            int mode = readCapture(in, 5000);
            if (mode != BACK && mode != ULTRA_WIDE_LENS && mode != FRONT && mode != TELE) return;
            out = new java.io.FileOutputStream(socket.getFileDescriptor());  // not its JNI stream
            client = new Client(socket, out, in, mode);
            frames = bytes = framesSaid = 0;
            Log.i("iDroidCamera", "a capture link: mode " + mode + (mode == FRONT ? " (front)"
                    : mode == ULTRA_WIDE_LENS ? " (ultrawide)" : mode == TELE ? " (telephoto)" : " (back)"));
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous);
            }
            Client active = client;
            activity.runOnUiThread(() -> {
                if (closed || current != active) return;
                if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    handler.post(() -> open(active));
                else activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
            });
            // Every read comes back through this loop, and a guest that goes away mid-capture
            // ends it: readCapture answers 0 for the end of a connection, for a reset (the
            // guest's process gone, its device closed under a burst) and for a read that an
            // exception class of its own ended. A guest that leaves the camera ends this
            // connection and nothing else — an exception is no reason to end the app.
            while (readCapture(in) == 1)
                handler.post(() -> captureStill(active));
            if (!closed) Log.i("iDroidCamera", "the guest ended the capture (" + frames + " frames, "
                    + bytes + " bytes sent)");
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed (" + frames + " frames, "
                    + bytes + " bytes sent)", e);
        } catch (RuntimeException e) {
            // A socket closed under a read (the guest's process ended, this link's release):
            // an exception class is no reason to end the app either.
            if (!closed) Log.w("iDroidCamera", "Capture connection ended", e);
        } finally {
            closeQuietly(in);
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    /**
     * One byte from the guest: 1 asks for a still, 0 ends the connection.
     *
     * <p>The descriptor is read through {@code java.io.FileInputStream}, not through
     * {@code LocalSocket.getInputStream()}: that read is a JNI call of the framework
     * (`android.net.LocalSocketImpl.read_native`), and a guest that went away mid-capture
     * makes it throw a {@code java.io.IOException} — "Connection reset by peer" — across the
     * JNI boundary. CheckJNI (which every build of this app has: it is debuggable, for
     * `run-as`) aborts the whole process on that, so the catch here never ran and the app
     * died with iOS. A plain FileInputStream's read is this app's own code all the way down.
     *
     * <p>The descriptor is duplicated first: closing one of two copies of a socket is not the
     * socket's close, so the client's own frames still go out while this one waits.
     */
    private static int readCapture(java.io.FileDescriptor fd) {
        return readCapture(fd, 0);
    }

    /** One byte, waiting at most `soTimeout` ms (0: as long as the guest takes). */
    private static int readCapture(java.io.FileDescriptor fd, int soTimeout) {
        java.io.FileDescriptor open = null;
        try {
            open = dup(fd);  // (so that each read has its own; closed below)
            if (soTimeout > 0) setReceiveTimeout(open, soTimeout);
            try (java.io.FileInputStream in = new java.io.FileInputStream(open)) {
                open = null;
                int b = in.read();
                return b < 0 ? 0 : b;
            }
        } catch (IOException | RuntimeException e) {
            // Closed under us (the link released, the guest gone), or nothing came: the
            // connection ends here, which is what the caller does with 0.
            return 0;
        } finally {
            closeQuietly(open);
        }
    }

    /**
     * SO_RCVTIMEO on a descriptor, a read that waits no longer than that: the socket's own
     * setSoTimeout is not this app's to call, and the option's value is this platform's
     * `timeval`, which the platform's own call writes from a count of milliseconds (its
     * constructor is not the app's to use).
     */
    private static void setReceiveTimeout(java.io.FileDescriptor fd, int ms) throws IOException {
        try {
            android.system.Os.setsockoptTimeval(fd, android.system.OsConstants.SOL_SOCKET,
                    android.system.OsConstants.SO_RCVTIMEO,
                    android.system.StructTimeval.fromMillis(ms));
        } catch (android.system.ErrnoException e) {
            // The read then waits as long as the guest takes, which is the same read without a
            // timeout: the connection ends when the guest's end does.
            throw new IOException("SO_RCVTIMEO: " + e, e);
        }
    }

    /** A duplicate of a descriptor, its failure as the connection's (the platform's is checked). */
    private static java.io.FileDescriptor dup(java.io.FileDescriptor fd) throws IOException {
        try {
            return android.system.Os.dup(fd);
        } catch (android.system.ErrnoException e) {
            throw new IOException("dup: " + e, e);
        }
    }

    /** Closes a descriptor, whatever the platform's call makes of it: the connection is over. */
    private static void closeQuietly(java.io.FileDescriptor fd) {
        if (fd == null) return;
        try {
            android.system.Os.close(fd);
        } catch (android.system.ErrnoException | RuntimeException ignored) {
        }
    }

    void permissionResult(boolean allowed) {
        Client client = current;
        if (client == null) return;
        if (allowed) handler.post(() -> open(client));
        else disconnect(client);
    }

    private void open(Client client) {
        if (closed || paused || current != client) return;
        releaseCamera();
        lost = false;
        handler.removeCallbacks(retry);
        final int opened = generation;
        activeClient = client;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client); return; }
        try {
            int facing = client.front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(activity, info, sizes) == null) continue;
                // The guest's ultra wide and telephoto are cameras of their own, opened by their
                // own id, and not a zoom on a logical one: a CONTROL_ZOOM_RATIO below 1 (or above
                // the longest lens) asks the phone's own HAL to switch lenses inside a capture
                // request, and this phone's HAL stops delivering frames when it is asked to. The
                // lens is the back camera whose focal length is the shortest (ultra wide) or the
                // longest (telephoto). The back lens at 1x is the logical camera itself.
                String lensId = id;
                Float zoom = null;
                if (client.lens == ULTRA_WIDE_LENS || client.lens == TELE) {
                    lensId = beyondPhysicalId(manager, info, client.lens == TELE);
                    if (lensId == null) continue;
                    CameraCharacteristics lens = manager.getCameraCharacteristics(lensId);
                    Size[] lensSizes = yuvSizes(lens);
                    if (lensSizes == null || stillSize(activity, lens, lensSizes) == null) continue;
                    info = lens;
                    sizes = lensSizes;
                }
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                final String openId = lensId;
                final CameraCharacteristics openInfo = info;
                final Size[] openSizes = sizes;
                manager.openCamera(openId, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        cameraRotation = rotation;
                        zoomRatio = zoom;
                        copyRotation = softwareRotation;
                        startPreview(client, openSizes, openInfo);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (opened != generation) { device.close(); return; }
                        if (camera == device) releaseCamera();
                        else device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device) releaseCamera();
                        else device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
            // Every back camera was tried and none names this lens as its own physical camera:
            // the guest asked for a lens this phone does not have (a telephoto no logical camera
            // lists, an ultra wide whose sensor is not a camera of its own), and its daemon says
            // so where the guest asked.
            Log.w("iDroidCamera", "no " + (client.lens == ULTRA_WIDE_LENS ? "ultra wide"
                    : client.lens == TELE ? "telephoto" : client.front ? "front" : "back") + " camera to open"
                    + " (mode " + client.lens + ", Camera2 ids " + java.util.Arrays.toString(manager.getCameraIdList()) + ")");
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    /**
     * The lenses the guest's D27 profile is prepared for: the first front and back cameras, and
     * the back camera's own physical cameras as "Back Ultra Wide Camera" (the shortest focal
     * length) and "Back Telephoto Camera" (the longest) where Camera2 names one at all. Both are
     * opened by their own id ({@link #beyondPhysicalId}), not as a zoom of the logical camera.
     */
    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            String name = facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front Camera" : "Back Camera";
            if (lenses.has(name)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            JSONObject lens = new JSONObject();
            lens.put("width", still.getWidth()).put("height", still.getHeight());
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
            Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focus != null) lens.put("hasAutoFocus", focus > 0);
            lenses.put(name, lens);
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue;
            // The back camera's own physical cameras, each a lens of the profile: the shortest
            // focal length is the ultra wide, the longest the telephoto. Each is its own camera
            // in Camera2 (its own id, its own geometry and formats), which is what the app opens
            // for that lens — and its own sensor, so the profile's numbers are the sensor's.
            if (!noUltraWide) lens(context, manager, info, ULTRA_WIDE, false, lenses);
            lens(context, manager, info, TELEPHOTO, true, lenses);
        }
        return lenses;
    }

    /**
     * Adds a back camera's physical lens to the inventory: the shortest or the longest focal
     * length, by its own id. Its size is the still size the app will stream at, its numbers the
     * sensor's own. Nothing is added where Camera2 names no such lens (API < 28, a back camera
     * that is not logical, every physical camera at the same focal length).
     */
    private static void lens(Context context, CameraManager manager, CameraCharacteristics logical,
                             String name, boolean longer, JSONObject lenses) {
        if (lenses.has(name)) return;
        String id = beyondPhysicalId(manager, logical, longer);
        if (id == null) return;
        try {
            CameraCharacteristics lens = manager.getCameraCharacteristics(id);
            Size[] sizes = yuvSizes(lens);
            if (sizes == null) return;
            Size still = stillSize(context, lens, sizes);
            if (still == null) return;
            JSONObject entry = new JSONObject();
            entry.put("width", still.getWidth()).put("height", still.getHeight());
            float[] focal = lens.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = lens.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = lens.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = lens.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                entry.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focal != null && focal.length > 0) entry.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) entry.put("LensFNumber", apertures[0]);
            Float focus = lens.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focus != null) entry.put("hasAutoFocus", focus > 0);
            lenses.put(name, entry);
        } catch (CameraAccessException | IllegalArgumentException | JSONException e) {
            // not readable: the profile is prepared without this lens
        }
    }

    /**
     * The id of a back camera's lens, shorter or longer than the logical camera's own focal
     * length (Camera2 lists the logical camera's, which is the wide lens's): the ultra wide is
     * the shortest, the telephoto the longest. Null where Camera2 names none.
     *
     * <p>The candidates are the logical camera's physical cameras ({@code getPhysicalCameraIds})
     * and, where that set is empty, every back-facing camera the manager lists: a phone's HAL is
     * free to publish its wide, ultra wide and telephoto as cameras of their own with no logical
     * camera over them, and that is what this phone's does. A candidate is the lens where its own
     * focal length is the longer (or shorter) one, and where it is a camera this app can open.
     */
    private static String beyondPhysicalId(CameraManager manager, CameraCharacteristics logical, boolean longer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (own == null || own.length == 0) return null;
        float best = own[0];
        String found = null;
        java.util.Set<String> candidates = new java.util.LinkedHashSet<>(logical.getPhysicalCameraIds());
        if (candidates.isEmpty()) {
            try {
                for (String id : manager.getCameraIdList()) {
                    try {
                        if (Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                                .equals(manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)))
                            candidates.add(id);
                    } catch (CameraAccessException | IllegalArgumentException e) {
                        // not readable: not this one
                    }
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                return null;  // the list itself is not readable
            }
        }
        for (String id : candidates) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && (longer ? f[0] > best : f[0] < best)) {
                    best = f[0];
                    found = id;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return found;
    }


    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(Client client, Size[] sizes, CameraCharacteristics info) {
        try {
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : stillSize(activity, info, sizes);
            Size preview = client.sentPreview != null ? client.sentPreview : previewSize(activity, sizes);
            if (preview == null) preview = still;
            reader = makeReader(client, preview, 0);
            if (!still.equals(preview))
                stillReader = makeReader(client, still, 1);
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client);
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        client.write(dimensions.array());
                        client.sentPreview = new Size(reader.getWidth(), reader.getHeight());
                        client.sentStill = new Size(still.getWidth(), still.getHeight());
                    }
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " (the guest's "
                          + (activeClient != null ? activeClient.lens : 0) + ") preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation);
                    configured.setRepeatingRequest(preview, null, handler);
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client); }
            }
        }, handler);
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    private ImageReader makeReader(Client client, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        // The guest reads a frame of exactly this size: a byte of slack here would put the
        // next header inside the previous frame.
        byte[] frame = new byte[payload + width * height * 3 / 2];
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        frame[0] = (byte) tag;
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        // Still capture serializes one frame in flight (sending && tag == 1 returns), so
        // 2 buffers suffice for the still reader while preview keeps 3 for smooth draining.
        int maxImages = tag == 1 ? 2 : 3;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean sending;

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                if (sending && tag == 1) return;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while the guest is busy consuming the last frame.
                    if (image == null || sending) return;
                    stillsSaid = android.os.SystemClock.elapsedRealtime();
                    retries = errors = 0;
                    header.putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    yuv.copy(frame, payload,
                            y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                            u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                            v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    if (tag == 0) {
                        frame[0] = 0;
                        if (client.pendingPreviewShots > 0) {
                            frame[0] = 1;
                            client.pendingPreviewShots--;
                        }
                    }
                }
                // The frame as it is now: the buffer is the next camera buffer's again as soon as
                // this returns, and the write happens on another thread (a frame of a preview
                // that went to another size or camera would go out wrong, or past its end).
                byte[] sendingFrame = frame.clone();
                sending = true;
                sender.post(() -> {
                    try {
                        client.write(sendingFrame);
                        ++frames;
                        bytes += sendingFrame.length;
                        long at = android.os.SystemClock.elapsedRealtime();
                        if (at - framesSaid >= 5000) {
                            // Said every five seconds while frames go out: a capture that is
                            // "recording" with this quiet has the guest not asking for them.
                            Log.i("iDroidCamera", frames + " frames, " + (bytes >> 10) + " KiB sent"
                                    + (tag == 1 ? " (a still)" : ""));
                            framesSaid = at;
                        }
                    } catch (IOException e) {
                        if (!closed) Log.w("iDroidCamera", "the guest's end of the capture is gone: " + e);
                        disconnect(client);
                    }
                    handler.post(() -> {
                        sending = false;
                        if (tag == 1) onImageAvailable(source);
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client || activeClient != client || session == null) return;
        if (stillsSaid != 0 && android.os.SystemClock.elapsedRealtime() - stillsSaid > 2000 && !closed)
            Log.w("iDroidCamera", "the record button came with no preview frames for "
                    + ((android.os.SystemClock.elapsedRealtime() - stillsSaid) / 1000)
                    + " s: the camera stopped, not the still");
        if (stillReader == null) { client.pendingPreviewShots++; return; }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    Log.w("iDroidCamera", "the still was not captured (" + failure.getReason() + ")"
                            + (failure.wasImageCaptured() ? ", its frame went out" : "") + "; the preview goes on");
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            // A still the device answered with an error is the guest's button, not the end of
            // the preview: the session is still there for the frames after it.
            Log.w("iDroidCamera", "the still was refused (" + e + "); the preview goes on");
            if (!closed) Log.i("iDroidCamera", frames + " frames, " + (bytes >> 10) + " KiB sent so far");
        }
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        activeClient = null;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    /**
     * Ends a connection from this side: the guest's read of the capture comes back an end, and
     * its writes are refused (which its daemon sees as the camera gone). The stream is closed
     * first — closing it is this app's own code — so no queued frame is left to fail through a
     * JNI write after the connection is gone.
     */
    private static void disconnect(Client client) {
        try { client.out.close(); } catch (IOException ignored) {}
        disconnect(client.socket);
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) handler.post(() -> open(client));
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
        }
        if (peer != null) disconnect(peer);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
