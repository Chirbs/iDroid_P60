// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 */
final class AudioLink {
    private static final String TAG = "iDroidAudio";
    private static final int FORMAT = 0x55414449;  // 'IDAU'

    private volatile boolean running = true;
    private boolean started;
    private int port = PanelLink.PORT + 1;
    private volatile Socket socket;
    private Thread thread;

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        Socket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private void run() {
        byte[] header = new byte[16];
        long playedMs = 0;  // how long this connection lasted, for the line a break writes
        while (running) {
            AudioTrack track = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);  // the port after the panel's
                s.setTcpNoDelay(true);
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                final long openedAt = android.os.SystemClock.elapsedRealtime();
                playedMs = 0;
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int tenth = rate / 10 * frame;  // bytes in 100 ms
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * tenth,
                                AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                track.play();
                // The track's own clock, not only the stream's: a device whose output is not
                // this rate resamples, and a track running faster than the samples come in is
                // one of the two ways sound carries nothing under a healthy link.
                Log.i(TAG, "playing " + rate + " Hz, " + channels + " channels, 16 bits; track "
                        + track.getSampleRate() + " Hz, buffer " + track.getBufferSizeInFrames() + " frames");
                // 20 ms of samples a wake, not 10: the track holds 80 ms ahead, so twice the
                // chunk still leaves it fed, and this thread wakes half as often to do it (with
                // one write of the same bytes, not two).
                byte[] samples = new byte[tenth / 5];
                final int target = rate * 8 / 100;      // frames the track should have ahead: 80 ms
                byte[] cushion = new byte[target * frame];  // that much silence
                float level = 0;                        // frames it has, averaged over half a second
                int written = 0;                        // frames given to it (wraps, as its position does)
                int playing = track.getSampleRate();    // the rate it plays at
                // What went wrong with it, once in five seconds and only where something did:
                // a track that keeps running dry (samples late or never), and one that is far
                // behind (its sound dropped). A link that plays and says nothing more is the
                // one the phone's server is feeding.
                int framesIn = 0, dry = 0, skips = 0;
                int peak = 0;                           // the loudest sample in that window
                long since = android.os.SystemClock.elapsedRealtime();
                while (running) {
                    in.readFully(samples);
                    framesIn += samples.length / frame;
                    for (int i = 0; i < samples.length; i += 2) {
                        int sample = (short) ((samples[i] & 0xff) | (samples[i + 1] << 8));
                        int level16 = sample < 0 ? -sample : sample;
                        if (level16 > peak) peak = level16;
                    }
                    int ahead = written - track.getPlaybackHeadPosition();
                    if (ahead <= 0) {
                        ++dry;
                        // Sound starts, or the track ran dry: samples arrive a cycle of the
                        // phone's mixer at a time and not evenly, so the track gets a head
                        // start, or it would run dry at every late cycle from here on.
                        written += Math.max(0, track.write(cushion, 0, cushion.length)) / frame;
                        level = target;
                    } else if (ahead * frame + in.available() > 3 * tenth) {
                        // Far behind (the track was held up): what is over 100 ms is lost,
                        // rather than the sound staying late.
                        int skip = Math.min(in.available(), ahead * frame + in.available() - tenth);
                        skip -= skip % frame;
                        skips += skip / frame;
                        while (skip > 0) skip -= in.skipBytes(Math.min(skip, samples.length));
                    }
                    // The phone's clock and this device's are not one (the emulator's differ
                    // by a thousandth): the track plays up to half a percent slower or
                    // faster, as it has less or more ahead than it should.
                    level += (ahead - level) / 50;
                    float off = Math.max(-1, Math.min(1, (level - target) / target));
                    int now = rate + Math.round(off * 10) * rate / 2000;
                    if (now != playing) {
                        track.setPlaybackRate(now);
                        playing = now;
                    }
                    int w = track.write(samples, 0, samples.length);
                    if (w < 0) throw new IOException("AudioTrack: " + w);
                    written += w / frame;
                    long at = android.os.SystemClock.elapsedRealtime();
                    playedMs = at - openedAt;  // the connection's uptime, for a break's line
                    // Said every five seconds, and not only where something went wrong: "no
                    // sound" is the question this line answers. The peak says which silence it
                    // is — all zeros with frames coming in is the phone mixing nothing into
                    // this device (a muted category, a media volume of 0, a session iOS never
                    // made current: apps' sound and not the system's), while a loud peak with
                    // nothing heard puts it on this side (the track, the output's route).
                    if (at - since >= 5000) {
                        Log.i(TAG, "in " + (at - since) / 1000 + " s: " + framesIn + " frames in, "
                                + dry + " dry, " + skips + " skipped behind, peak " + peak
                                + " of " + Short.MAX_VALUE + ", playing at " + playing + " Hz");
                        since = at;
                        framesIn = dry = skips = 0;
                        peak = 0;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, gone, or no way to play this: try again. The difference
                // matters: a link that ends after a second of sound and one that never opened
                // both read as "no sound", and the phone's log only says the client left.
                Log.w(TAG, "the audio link: " + e + (playedMs > 0 ? " (after " + playedMs + " ms)" : ""));
            } finally {
                synchronized (this) {
                    socket = null;
                }
                if (track != null) track.release();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
