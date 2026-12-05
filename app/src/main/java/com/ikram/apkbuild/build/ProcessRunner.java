package com.ikram.apkbuild.build;

import com.ikram.apkbuild.Util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Jalankan perintah subprocess + streaming stdout/stderr ke log. */
public class ProcessRunner {
    private final Util.Log log;
    private final File workDir;

    public ProcessRunner(Util.Log log, File workDir) {
        this.log = log;
        this.workDir = workDir;
    }

    /** Return true jika exit code 0. Baris error (prefix umum) masuk ke problem(). */
    public boolean run(List<String> cmd, String tag) {
        ProcessBuilder pb = new ProcessBuilder(new ArrayList<>(cmd));
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            log.problem("  [" + tag + "] tidak bisa jalankan: " + e.getMessage());
            return false;
        }
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[8192];
            int n;
            StringBuilder line = new StringBuilder();
            while ((n = in.read(buf)) != -1) {
                for (int i = 0; i < n; i++) {
                    char c = (char) (buf[i] & 0xFF);
                    if (c == '\n') { emit(tag, line.toString()); line.setLength(0); }
                    else line.append(c);
                }
            }
            if (line.length() > 0) emit(tag, line.toString());
        } catch (IOException ignored) {}
        int exit;
        try { exit = p.waitFor(); }
        catch (InterruptedException e) { exit = -1; }
        if (exit != 0) log.problem("  [" + tag + "] exit=" + exit);
        return exit == 0;
    }

    private void emit(String tag, String line) {
        String s = line.trim();
        if (s.isEmpty()) return;
        if (isError(s)) log.problem("  [" + tag + "] " + s);
        else log.log("  [" + tag + "] " + s);
    }

    private boolean isError(String s) {
        String l = s.toLowerCase();
        return l.contains("error:") || l.contains("exception") || l.contains("cannot be resolved")
                || l.contains("failed") || l.contains("unresolved") || l.contains("not found")
                || l.contains("warning: [deprecation]") == false && false;
    }
}
