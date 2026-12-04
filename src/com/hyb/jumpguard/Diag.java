package com.hyb.jumpguard;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 轻量诊断日志：写到应用外部私有目录（/sdcard/Android/data/包名/files/guard.log），
 * 不联网、不上传，超过 200KB 自动清空重来。
 */
final class Diag {

    private static final long MAX = 200 * 1024;
    private static File file;

    private Diag() {
    }

    static synchronized void init(Context c) {
        if (file != null) {
            return;
        }
        try {
            File dir = c.getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            dir.mkdirs();
            File f = new File(dir, "guard.log");
            if (f.length() > MAX) {
                f.delete();
            }
            file = f;
        } catch (Throwable ignored) {
        }
    }

    static synchronized void w(String msg) {
        if (file == null) {
            return;
        }
        try {
            if (file.length() > MAX) {
                file.delete();
            }
            FileWriter fw = new FileWriter(file, true);
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            fw.write(ts + " " + msg + "\n");
            fw.close();
        } catch (Throwable ignored) {
        }
    }
}
