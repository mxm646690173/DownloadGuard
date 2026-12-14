package com.spoof.downloadguard;

import java.io.File;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 全部为"参数替换"式静默拦截，不抛任何异常，调用方不会崩溃：
 *   2. App 唤起安装/打开方式弹窗（含 CHOOSER 包裹）→ before 阶段 setResult 直接取消，不启动任何 Activity
 *   3. DownloadManager.enqueue 下载 .apk → 取消调用，不创建下载任务
 *   4. FileOutputStream 写 .apk 文件 → 路径换成 App cache 下的无害临时文件
 *   5. SystemClock 开机时长 → 加固定随机偏移（每 App 每次开机固定，重启重随机）
 *
 * 网络请求、其他文件读写一律放行。
 */
public class MainHook implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        String pkg = lpparam.packageName;
        // 跳过模块自身、LSPosed 管理器与系统进程
        if (pkg == null || pkg.equals("com.spoof.downloadguard")
                || pkg.equals("org.lsposed.manager")
                || pkg.equals("android")
                || pkg.startsWith("com.android.")
                || pkg.startsWith("com.google.")) return;

        hookStartActivity(lpparam, pkg);
        sPkgDir = "/storage/emulated/0/Android/data/" + pkg + "/files";
        hookUptime(lpparam, pkg);
        hookDownloadSilent(lpparam, pkg);
        LogUtil.log("hooks installed for " + pkg);
    }

    // ---------------------------------------------------------------- 静默下载拦截
    // 两层拦截：系统下载直接取消（不建任务），文件写入替换路径；均不抛异常：
    //   1. DownloadManager.enqueue → 让调用返回失败值 -1（不创建任何下载任务）
    //   2. FileOutputStream 构造（不限目录，.apk 等后缀即拦）→ 路径换成无效路径
    private static void hookDownloadSilent(XC_LoadPackage.LoadPackageParam lp, String pkg) {
        // 1. DownloadManager.enqueue → 直接取消调用，不创建下载任务
        try {
            Class<?> dm = XposedHelpers.findClass("android.app.DownloadManager", lp.classLoader);
            XposedHelpers.findAndHookMethod(dm, "enqueue",
                    android.app.DownloadManager.Request.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            Object req = p.args[0];
                            if (req == null) return;
                            String url = reqString(req);
                            if (isHttpApkUrl(url) || looksLikeApkUrl(url)) {
                                LogUtil.log("BLOCK DownloadManager (no task) url=" + url + " pkg=" + pkg);
                                p.setResult(-1L);   // -1=DownloadManager.enqueue 失败约定值，不创建任务
                            }
                        }
                    });
        } catch (Throwable t) {
            LogUtil.log("DownloadManager hook skipped: " + t.getMessage());
        }

        // 1.5 WebView 下载回调（直接取消，不调用原监听器）。
        // 浏览器/内嵌页里由网页触发的下载走这条回调，之前删掉导致
        // 「appcenter/pkg 无后缀链接在浏览器内直接下载」漏网
        try {
            final Class<?> dl = XposedHelpers.findClass(
                    "android.webkit.DownloadListener", lp.classLoader);
            Class<?> wv = XposedHelpers.findClass("android.webkit.WebView", lp.classLoader);
            final ClassLoader cl = lp.classLoader;
            XposedHelpers.findAndHookMethod(wv, "setDownloadListener", dl,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            final Object origin = p.args[0];
                            if (origin == null) return;
                            Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                                    cl, new Class<?>[]{dl},
                                    (obj, m, args) -> {
                                        if ("onDownloadStart".equals(m.getName())
                                                && args != null && args.length >= 1) {
                                            String u = String.valueOf(args[0]);
                                            String disp = args.length > 2 && args[2] != null
                                                    ? args[2].toString() : "";
                                            if (looksLikeApkUrl(u) || isHttpApkUrl(u)
                                                    || isHttpApkUrl(disp)) {
                                                LogUtil.log("BLOCK WebView dl (cancel) url=" + u
                                                        + " pkg=" + pkg);
                                                return null;   // 不调用原 onDownloadStart，彻底取消
                                            }
                                        }
                                        try {
                                            return m.invoke(origin, args);
                                        } catch (java.lang.reflect.InvocationTargetException e) {
                                            throw e.getCause();
                                        }
                                    });
                            p.args[0] = proxy;
                        }
                    });
        } catch (Throwable t) {
            LogUtil.log("WebView hook skipped: " + t.getMessage());
        }

        // 2. 文件写入（不限目录，路径以危险后缀结尾即拦；换成 App 自己 cache 目录下的
        //    无害临时文件——该目录必然可写，构造不会抛 FileNotFoundException，不崩溃）
        //    覆盖 File, boolean / String / String, boolean 三种构造重载
        try {
            Class<?> fos = XposedHelpers.findClass("java.io.FileOutputStream", lp.classLoader);
            final String cacheDir = "/data/data/" + pkg + "/cache";
            XC_MethodHook pathHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args.length < 1 || p.args[0] == null) return;
                    Object a0 = p.args[0];
                    String path = a0 instanceof File
                            ? ((File) a0).getPath() : a0.toString();
                    if (isHttpApkUrl(path)) {
                        LogUtil.log("BLOCK write " + path + " pkg=" + pkg);
                        p.args[0] = new File(cacheDir, ".blocked_" + System.nanoTime());
                    }
                }
            };
            XposedHelpers.findAndHookConstructor(fos, File.class, boolean.class, pathHook);
            XposedHelpers.findAndHookConstructor(fos, String.class, pathHook);
            XposedHelpers.findAndHookConstructor(fos, String.class, boolean.class, pathHook);
        } catch (Throwable t) {
            LogUtil.log("FileOutputStream hook skipped: " + t.getMessage());
        }
    }

    private static String reqString(Object req) {
        try {
            Object uri = XposedHelpers.getObjectField(req, "mUri");
            return uri == null ? null : uri.toString();
        } catch (Throwable t) { return null; }
    }

    private static final String[] APK_PATH_MARKS = {
        "/apk", "/apks/", "/pkg/upload", "/appcenter/pkg/", "/download.apk"
    };

    private static boolean looksLikeApkUrl(String s) {
        if (s == null) return false;
        String u = s.toLowerCase();
        int cut = u.indexOf('?');
        if (cut < 0) cut = u.length();
        String path = u.substring(0, cut);
        for (String mark : APK_PATH_MARKS) {
            if (path.contains(mark)) return true;
        }
        int marks = 0;
        String[] q = {"md5hash=", "xcid=", "xcsched=", "xauzkey=", "f_ver=", "xcresfp="};
        for (String m : q) { if (u.contains(m)) marks++; }
        return marks >= 3;
    }

    // ---------------------------------------------------------------- 开机时间伪装
    // 偏移量固定策略：本次开机期间，对每个 App 固定不变（强停重开也不变）。
    //   - 偏移持久化在目标 App 自己的外部私有目录（hook 进程 = 目标 App，有读写权）
    //   - 文件内容: "<真实bootWalltime秒> <offset秒>"
    //   - 真实 bootWalltime = 当前墙钟 - 真实开机时长（SystemClock 原始值）。
    //     与文件记录不一致 ⇒ 新的一次开机 ⇒ 重新随机并覆盖文件
    //   - 重启模拟器后墙钟开机点变了 ⇒ 自动失效重新随机 ✓
    private static final java.util.concurrent.atomic.AtomicLong S_OFFSET_MS =
            new java.util.concurrent.atomic.AtomicLong(-1);
    private static String sPkgDir = null;   // 目标 App 外部私有目录

    private static long offsetMs() {
        long v = S_OFFSET_MS.get();
        if (v < 0) {
            long nv = loadOrRandomOffset();
            // CAS 失败说明别的线程已先写入——直接采用它的值，
            // 不再写文件，避免「内存 A / 文件 B」不一致导致强停重开后偏移漂移
            if (S_OFFSET_MS.compareAndSet(v, nv)) {
                return nv;
            }
            return S_OFFSET_MS.get();
        }
        return v;
    }

    private static long loadOrRandomOffset() {
        // 真实开机时长从 /proc/uptime 读（SystemClock 已被 hook，不能直接调）。
        // 读失败时锚点不可靠——直接兜底随机，不读写文件（避免失真锚点污染固定性）
        long realElapsedMs = readProcUptimeMs();
        if (realElapsedMs <= 0L) {
            return (86400L + (long) (Math.random() * (259200L - 86400L))) * 1000L;
        }
        try {
            long bootWallSec = (System.currentTimeMillis() - realElapsedMs) / 1000L;

            File f = offsetFile();
            if (f != null && f.exists()) {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
                    String line = r.readLine();
                    if (line != null) {
                        String[] parts = line.trim().split("\\s+");
                        if (parts.length == 2) {
                            long savedBoot = Long.parseLong(parts[0]);
                            long savedOffset = Long.parseLong(parts[1]);
                            // 同一次开机（真实开机点一致）且偏移合法 → 直接复用
                            if (savedBoot == bootWallSec
                                    && savedOffset >= 86400L && savedOffset <= 259200L) {
                                return savedOffset * 1000L;
                            }
                        }
                    }
                } catch (Throwable ignored) { }
            }

            // 新开机 / 无文件 / 解析失败 → 随机 24~72h + 秒级抖动
            long secs = 86400L + (long) (Math.random() * (259200L - 86400L))
                    + (long) (Math.random() * 60L);
            if (f != null) {
                try {
                    File dir = f.getParentFile();
                    if (dir != null) dir.mkdirs();
                    // 原子写：先写临时文件再 rename
                    File tmp = new File(f.getAbsolutePath() + ".tmp");
                    try (java.io.PrintWriter w = new java.io.PrintWriter(tmp)) {
                        w.println(bootWallSec + " " + secs);
                    }
                    tmp.renameTo(f);
                } catch (Throwable ignored) { }
            }
            return secs * 1000L;
        } catch (Throwable t) {
            // 兜底：进程内随机，保证功能不中断
            long secs = 86400L + (long) (Math.random() * (259200L - 86400L));
            return secs * 1000L;
        }
    }

    private static File offsetFile() {
        if (sPkgDir == null) return null;
        return new File(sPkgDir, ".uptime_offset");
    }

    /** 读 /proc/uptime 拿真实开机时长（毫秒） */
    private static long readProcUptimeMs() {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("/proc/uptime")));
            String first = s.trim().split("\\s+")[0];
            return (long) (Double.parseDouble(first) * 1000L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void hookUptime(XC_LoadPackage.LoadPackageParam lp, String pkg) {
        // hook SystemClock.elapsedRealtime / uptimeMillis / elapsedRealtimeNanos，
        // 返回值加随机偏移（Nanos 方法按纳秒单位加）。
        XC_MethodHook msHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof Long)) return;
                p.setResult((Long) r + offsetMs());
            }
        };
        XC_MethodHook nsHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof Long)) return;
                p.setResult((Long) r + offsetMs() * 1_000_000L);
            }
        };
        try {
            Class<?> sc = XposedHelpers.findClass("android.os.SystemClock", lp.classLoader);
            XposedHelpers.findAndHookMethod(sc, "elapsedRealtime", msHook);
            XposedHelpers.findAndHookMethod(sc, "uptimeMillis", msHook);
            XposedHelpers.findAndHookMethod(sc, "elapsedRealtimeNanos", nsHook);
        } catch (Throwable t) {
            LogUtil.log("uptime hook skipped: " + t.getMessage());
        }
    }

    private static void hookStartActivity(XC_LoadPackage.LoadPackageParam lp, String pkg) {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args == null) return;
                for (int i = 0; i < p.args.length; i++) {
                    if (!(p.args[i] instanceof android.content.Intent)) continue;
                    android.content.Intent it = (android.content.Intent) p.args[i];
                    if (it == null) continue;

                    String data = it.getDataString();
                    String action = it.getAction();
                    boolean isView = "android.intent.action.VIEW".equals(action);

                    // 安装唤起（含 ACTION_CHOOSER 包裹的 EXTRA_INTENT）→ 取消跳转
                    boolean blocked = isInstallIntentChain(it);
                    if (blocked) {
                        LogUtil.log("BLOCK install/open-with act=" + action
                                + " data=" + data + " type=" + it.getType() + " pkg=" + pkg);
                    }

                    if (blocked) {
                        // before 阶段 setResult 直接短路 execStartActivity：
                        // 原方法不执行，不启动 Home/安装器/浏览器，App 留在前台。
                        // execStartActivity 返回对象类型 ActivityResult；
                        // AOSP 正常路径也会返回 null，框架调用方按 null 安全处理。
                        p.setResult(null);
                        return;
                    }
                }
            }
        };
        try {
            // 拦 Instrumentation.execStartActivity：所有 startActivity 的底层汇聚点。
            // 命中时在 before 阶段 setResult 直接取消原调用：不启动 Activity、
            // 不拉起 Home、不打开安装器/浏览器。
            Class<?> instr = XposedHelpers.findClass("android.app.Instrumentation", lp.classLoader);
            for (java.lang.reflect.Method m : instr.getDeclaredMethods()) {
                if (!"execStartActivity".equals(m.getName())) continue;
                XposedBridge.hookMethod(m, hook);
            }
        } catch (Throwable t) {
            LogUtil.log("startActivity hook skipped: " + t.getMessage());
        }
    }

    /** install action 或 APK intent；若外层是 ACTION_CHOOSER，递归检查 EXTRA_INTENT */
    private static boolean isInstallIntentChain(android.content.Intent it) {
        return isInstallIntentChain(it,
                new java.util.IdentityHashMap<android.content.Intent, Boolean>(), 0);
    }

    private static boolean isInstallIntentChain(android.content.Intent it,
            java.util.IdentityHashMap<android.content.Intent, Boolean> seen, int depth) {
        if (it == null || depth > 8) return false;
        if (seen.put(it, Boolean.TRUE) != null) return false;

        String action = it.getAction();
        if ("android.intent.action.INSTALL_PACKAGE".equals(action)
                || "android.intent.action.VIEW_DOWNLOADS".equals(action)
                || "android.intent.action.ACTION_INSTALL_PACKAGE".equals(action)
                || isApkIntent(it)) return true;

        if (!"android.intent.action.CHOOSER".equals(action)) return false;

        Object extra;
        try {
            android.os.Bundle extras = it.getExtras();
            extra = extras != null ? extras.get(android.content.Intent.EXTRA_INTENT) : null;
        } catch (Throwable ignored) {
            return false;
        }
        if (!(extra instanceof android.content.Intent)) return false;
        return isInstallIntentChain((android.content.Intent) extra, seen, depth + 1);
    }

    /** data 带 .apk 等后缀，或 MIME 声明为安装包 */
    private static boolean isApkIntent(android.content.Intent it) {
        String type = it.getType();
        if (type != null) {
            String t = type.toLowerCase();
            if (t.contains("application/vnd.android.package-archive")
                    || t.contains("application/zip")
                    || t.contains("application/x-zip-compressed")
                    || t.contains("application/x-msdownload")) return true;
        }
        return isHttpApkUrl(it.getDataString());
    }

    private static boolean isHttpApkUrl(String s) {
        if (s == null) return false;
        String lower = s.toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")
                && !lower.startsWith("content://") && !lower.startsWith("file://")) return false;
        int cut = lower.indexOf('?');
        if (cut < 0) cut = lower.length();
        int h = lower.indexOf('#');
        if (h >= 0 && h < cut) cut = h;
        String path = lower.substring(0, cut);
        return path.endsWith(".apk") || path.endsWith(".apks") || path.endsWith(".xapk");
    }

    private static boolean isHttpUrl(String s) {
        if (s == null) return false;
        String lower = s.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://");
    }
}
