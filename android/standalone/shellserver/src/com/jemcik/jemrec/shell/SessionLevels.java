package com.jemcik.jemrec.shell;

/** Only peaks and times cross the authenticated local connection, never raw samples. */
final class SessionLevels {
    private long last = -1, signal = -1;
    private int far, near;
    synchronized void accept(short[] pcm, int frames, long now) {
        if (frames <= 0) return;
        if (signal < 0) signal = now;
        int remote = 0;
        for (int i = 0; i < frames*2; i += 2) {
            near = Math.max(near, Math.abs((int) pcm[i]));
            remote = Math.max(remote, Math.abs((int) pcm[i+1]));
        }
        last = now;
        far = Math.max(far, remote);
        if (remote >= 104) signal = now; // approximately -50 dBFS
    }
    synchronized String poll() {
        String line = last + " " + signal + " " + far + " " + near;
        far = near = 0;
        return line;
    }
}
