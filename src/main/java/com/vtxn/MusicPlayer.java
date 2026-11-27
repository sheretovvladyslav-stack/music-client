package com.vtxn;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.BitstreamException;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Decodes mp3 files with JLayer and plays them through javax.sound. */
public final class MusicPlayer {
    public static final MusicPlayer INSTANCE = new MusicPlayer();

    private final List<Path> queue = new ArrayList<>();
    private final AtomicInteger generation = new AtomicInteger();

    private volatile Path current;
    private volatile boolean playing;
    private volatile boolean paused;
    private volatile boolean loop;
    private volatile float volume = 0.5f;
    private volatile long positionMs;
    private volatile long durationMs;

    // trim range (fractions of the song) and pending seek request
    private volatile float rangeStart = 0f;
    private volatile float rangeEnd = 1f;
    private volatile long seekToMs = -1;

    // duration cache (only touched by the player thread)
    private Path measuredPath;
    private long measuredSize = -1;
    private long measuredMs;

    private MusicPlayer() {}

    // ---------- public API ----------

    public synchronized void play(Path path) {
        int gen = generation.incrementAndGet();
        current = path;
        playing = true;
        paused = false;
        positionMs = 0;
        durationMs = 0;
        rangeStart = 0f;
        rangeEnd = 1f;
        seekToMs = -1;
        Thread t = new Thread(() -> run(gen, path), "VTxn-Player");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        generation.incrementAndGet();
        playing = false;
        paused = false;
        positionMs = 0;
    }

    public void togglePause() {
        if (playing) paused = !paused;
    }

    /** Skip to the next queued song, or stop if the queue is empty. */
    public void next() {
        if (!playNextFromQueue()) stop();
    }

    /** Adds to the queue; starts playing right away if nothing is playing. */
    public void enqueue(Path path) {
        synchronized (queue) {
            queue.add(path);
        }
        if (!playing) playNextFromQueue();
    }

    /**
     * Adds every given song to the queue in a fresh random order (songs already
     * queued are skipped). Starts playing right away if nothing is playing.
     * Returns how many songs were added.
     */
    public int enqueueAllShuffled(List<Path> songs) {
        List<Path> shuffled = new ArrayList<>(songs);
        Collections.shuffle(shuffled);
        int added = 0;
        synchronized (queue) {
            for (Path p : shuffled) {
                if (!queue.contains(p)) {
                    queue.add(p);
                    added++;
                }
            }
        }
        if (!playing) playNextFromQueue();
        return added;
    }

    public List<Path> queueSnapshot() {
        synchronized (queue) {
            return new ArrayList<>(queue);
        }
    }

    public int queueSize() {
        synchronized (queue) {
            return queue.size();
        }
    }

    public void removeFromQueue(int index) {
        synchronized (queue) {
            if (index >= 0 && index < queue.size()) queue.remove(index);
        }
    }

    public void clearQueue() {
        synchronized (queue) {
            queue.clear();
        }
    }

    /** Jump to a position (in ms) of the current song. Ignored when nothing is playing. */
    public void seekMs(long ms) {
        if (playing) seekToMs = Math.max(0, ms);
    }

    /** Only the part of the song between start and end (fractions 0..1) will play. */
    public void setRange(float start, float end) {
        start = Math.max(0f, Math.min(1f, start));
        end = Math.max(0f, Math.min(1f, end));
        if (end - start < 0.005f) return;
        rangeStart = start;
        rangeEnd = end;
    }

    public float rangeStart() { return rangeStart; }
    public float rangeEnd() { return rangeEnd; }

    public Path current() { return current; }
    public boolean isPlaying() { return playing; }
    public boolean isPaused() { return paused; }
    public boolean isLoop() { return loop; }
    public void setLoop(boolean loop) { this.loop = loop; }
    public float volume() { return volume; }
    public void setVolume(float v) { this.volume = Math.max(0f, Math.min(1f, v)); }
    public long positionMs() { return positionMs; }
    public long durationMs() { return durationMs; }

    // ---------- internals ----------

    private boolean playNextFromQueue() {
        Path next;
        synchronized (queue) {
            next = queue.isEmpty() ? null : queue.remove(0);
        }
        if (next == null) return false;
        play(next);
        return true;
    }

    private void run(int gen, Path start) {
        Path path = start;
        long startMs = -1; // -1 = begin at the start of the trim range
        try {
            while (gen == generation.get()) {
                boolean failed = false;
                long result = -1;
                try {
                    result = decodeAndPlay(gen, path, startMs);
                } catch (Exception e) {
                    failed = true;
                    System.err.println("[V_Txn] Failed to play " + path + ": " + e);
                }
                if (gen != generation.get()) return;

                if (!failed && result >= 0) { // a seek: restart the stream at that position
                    startMs = result;
                    continue;
                }
                startMs = -1;

                if (loop && !failed && positionMs > 0) {
                    positionMs = 0;
                    continue;
                }
                Path next;
                synchronized (queue) {
                    next = queue.isEmpty() ? null : queue.remove(0);
                }
                if (next == null) break;
                path = next;
                current = next;
                positionMs = 0;
                durationMs = 0;
                rangeStart = 0f;
                rangeEnd = 1f;
                seekToMs = -1;
            }
        } finally {
            synchronized (this) {
                if (gen == generation.get()) {
                    playing = false;
                    paused = false;
                    positionMs = 0;
                }
            }
        }
    }

    /** Exact length of the audio by walking all frame headers (handles VBR and big ID3 tags). */
    private long measureDuration(Path path, long size) {
        if (path.equals(measuredPath) && size == measuredSize) return measuredMs;
        double total = 0;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path), 1 << 16)) {
            Bitstream bs = new Bitstream(in);
            try {
                Header h;
                while ((h = bs.readFrame()) != null) {
                    total += h.ms_per_frame();
                    bs.closeFrame();
                }
            } catch (Exception ignored) {
                // keep whatever we measured so far
            } finally {
                try {
                    bs.close();
                } catch (BitstreamException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        measuredPath = path;
        measuredSize = size;
        measuredMs = (long) total;
        return measuredMs;
    }

    private long rangeStartMs(long dur) {
        return dur > 0 ? (long) (rangeStart * dur) : 0;
    }

    private long rangeEndMs(long dur) {
        return dur > 0 ? (long) (rangeEnd * dur) : Long.MAX_VALUE;
    }

    /**
     * Plays the song from startMs (or from the trim start when startMs is -1).
     *
     * @return -1 when the song / trimmed range finished, otherwise a position in ms to restart from (seek).
     */
    private long decodeAndPlay(int gen, Path path, long startMs) throws Exception {
        long size = Files.size(path);
        long dur = measureDuration(path, size);
        durationMs = dur;

        try (InputStream in = new BufferedInputStream(Files.newInputStream(path), 1 << 16)) {
            Bitstream bs = new Bitstream(in);
            Decoder decoder = new Decoder();
            SourceDataLine line = null;
            boolean lineStopped = false;
            double pos = 0;
            try {
                long rs = rangeStartMs(dur);
                long re = rangeEndMs(dur);
                long begin = startMs >= 0 ? startMs : rs;
                begin = Math.max(rs, Math.min(begin, Math.max(rs, re - 100)));

                Header h = bs.readFrame();

                // fast-forward without decoding...
                while (h != null && pos + h.ms_per_frame() <= begin - 300) {
                    pos += h.ms_per_frame();
                    bs.closeFrame();
                    h = bs.readFrame();
                }
                // ...then decode (and discard) the last few frames so the decoder is warmed up
                while (h != null && pos < begin) {
                    decoder.decodeFrame(h, bs);
                    pos += h.ms_per_frame();
                    bs.closeFrame();
                    h = bs.readFrame();
                }
                positionMs = (long) pos;

                while (h != null && gen == generation.get()) {
                    long req = seekToMs;
                    if (req >= 0) {
                        seekToMs = -1;
                        return req;
                    }
                    rs = rangeStartMs(dur);
                    re = rangeEndMs(dur);
                    if (pos >= re) break;           // reached the end handle
                    if (pos < rs - 100) return rs;  // start handle moved past the playhead

                    SampleBuffer buf = (SampleBuffer) decoder.decodeFrame(h, bs);

                    if (line == null) {
                        AudioFormat fmt = new AudioFormat(decoder.getOutputFrequency(), 16,
                                decoder.getOutputChannels(), true, false);
                        line = AudioSystem.getSourceDataLine(fmt);
                        line.open(fmt);
                        line.start();
                    }

                    while (paused && gen == generation.get() && seekToMs < 0) {
                        if (!lineStopped) {
                            line.stop();
                            lineStopped = true;
                        }
                        Thread.sleep(40);
                    }
                    if (lineStopped && gen == generation.get()) {
                        line.start();
                        lineStopped = false;
                    }
                    if (gen != generation.get()) break;
                    if (seekToMs >= 0) continue; // handle the seek at the top of the loop

                    short[] samples = buf.getBuffer();
                    int n = buf.getBufferLength();
                    float vol = volume;
                    byte[] out = new byte[n * 2];
                    for (int i = 0; i < n; i++) {
                        int v = (int) (samples[i] * vol);
                        out[i * 2] = (byte) v;
                        out[i * 2 + 1] = (byte) (v >> 8);
                    }
                    line.write(out, 0, out.length);

                    pos += h.ms_per_frame();
                    positionMs = (long) pos;

                    bs.closeFrame();
                    h = bs.readFrame();
                }
                if (line != null && gen == generation.get()) line.drain();
                return -1;
            } finally {
                if (line != null) {
                    line.stop();
                    line.close();
                }
                try {
                    bs.close();
                } catch (BitstreamException ignored) {
                }
            }
        }
    }
}
