package com.jdh.simplehe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 简单鹤音形挂载 3.7。
 *
 * <p>策略：<b>该码下简单鹤的全部候选排在最前，豆包自己的候选原样接在后面</b>，
 * 一个都不删。空格按简单鹤首选上屏。
 *
 * <p>点击对齐：{@code onCandidateBarItemButtonUp} 是 native 方法，
 * 上屏由 libkeyboard.so 按它自己的候选 ID 完成，改 Java 侧的字符串不参与取词。
 * 所以不走"改标签"，而是在上屏边界把结果换成用户按下时看到的那一格：
 *
 * <ul>
 *   <li>候选快照时记录整屏 {@code shown[]}（我们画的）及豆包原生首选；</li>
 *   <li>触摸抬起时读第 2 个参数（实测是被点格子的索引），
 *       目标词 = {@code shown[index]}，同时记下豆包准备上屏的那个词；</li>
 *   <li>在 {@code DoCommit} 和 {@code InputConnectionWrapper.commitText}
 *       两个边界上做替换，前者管 Java 记账，后者管真正落到输入框的文本。</li>
 * </ul>
 *
 * <p>2.7 优化：扁平无对象词库（int[] 编码索引 + 单一 byte[] 池）、精确下标对齐辅助串、
 * 精确 Hook 5 参 DoCommit、跨码清理残留状态、仅放行主进程。
 */
public final class HeEntry implements IXposedHookLoadPackage {
    private static final String TARGET = "com.bytedance.android.doubaoime";
    private static final String KEYBOARD_JNI = TARGET + ".KeyboardJni";
    private static final String IC_WRAPPER = "com.bytedance.android.input.editor.InputConnectionWrapper";
    private static final String MODULE_PKG = "com.jdh.simplehe";
    private static final String DICT_ASSET = "assets/jdh_dict_multi.txt";

    private static final String CONFIG_FILE = "/sdcard/Download/jdh_config";
    private static final String SWITCH_FILE = "/sdcard/Download/jdh_enable";
    private static final String MODE_FILE = "/sdcard/Download/jdh_mode";

    private static final int ARG_WORDS = 2;
    private static final int ARG_AUX_1 = 3;
    private static final int ARG_AUX_2 = 4;
    private static final int ARG_CODE = 6;
    private static final int ARG_IDS = 8;
    private static final int ARG_TYPES = 10;
    private static final int ARG_OFFSETS = 18;
    private static final int ARG_MODE = 27;

    private static final int MODE_DOUBLE_SPELL = 3;
    private static final int FN_KEY_SPACE = 0x03;
    private static final int FN_KEY_STOP = 0x21;

    // ---- 配置 ----
    private static volatile boolean cfgEnabled = true;
    private static volatile boolean cfgMergeAll = true;
    private static volatile boolean cfgMergePrefix = false;
    private static volatile boolean cfgClickFix = true;
    private static volatile boolean cfgSpaceOverride = true;
    private static volatile boolean cfgDebug = false;
    private static volatile int cfgMinExactLen = 1;
    private static volatile int cfgMaxTotal = 24;
    private static volatile long cfgSpaceTtlMs = 1500L;
    private static volatile long cfgClickTtlMs = 2500L;
    private static volatile boolean cfgTypefaceCache = true;
    private static volatile boolean cfgSwipeDown = true;
    private static volatile boolean cfgSwipeLabel = true;
    private static volatile float cfgSwipeThresholdDp = 30f;

    // ---- MIUI 字体回退缓存 ----
    /*
     * 背景（实测字节码）：miui.util.TypefaceHelper.checkFallbackFont(Typeface) 是
     * public static synchronized，内部拿 sFontMap.get(weight) 与**入参**比较，
     * 存进去的却是它自己新建的字体对象，两者永不相等，于是每次调用都重新执行
     * createTypeface() -> FontCollection::init()，并且全程持类锁。
     * 豆包键盘滑动时每帧都会走这条路径，帧就被卡住。
     * 这里按「入参实例 + 字重/样式」补一层真正有效的缓存，只让第一次真正构建。
     */
    private static final class TfCacheEntry {
        final WeakReference<Object> in;
        final Object out;
        TfCacheEntry(Object in, Object out) {
            this.in = new WeakReference<>(in);
            this.out = out;
        }
        boolean matches(Object candidate) {
            return candidate != null && in.get() == candidate;
        }
    }

    private static final Map<String, TfCacheEntry> TF_CACHE = new HashMap<>();
    private static int tfCacheHits;
    private static int tfCacheMiss;

    // ---- 扁平词库（仅 3 个基本类型数组，避免 50 万常驻堆对象拖慢 GC） ----
    private static final class FlatDict {
        final int[] keys;     // 升序排列的编码打包值（每字母 5 bit，支持 1~6 码）
        final long[] meta;    // 高 44 bit: pool 起始偏移；低 20 bit: 字节长度
        final byte[] pool;    // 连续 UTF-8 词串池（词间单空格分隔）
        final int maxCodeLen;

        FlatDict(int[] keys, long[] meta, byte[] pool, int maxCodeLen) {
            this.keys = keys;
            this.meta = meta;
            this.pool = pool;
            this.maxCodeLen = maxCodeLen;
        }

        int size() {
            return keys.length;
        }

        String[] get(String code) {
            int key = packCode(code);
            if (key < 0) return null;
            int idx = Arrays.binarySearch(keys, key);
            if (idx < 0) return null;
            long m = meta[idx];
            int start = (int) (m >>> 20);
            int len = (int) (m & 0xFFFFFL);
            if (len <= 0) return null;
            String raw = new String(pool, start, len, StandardCharsets.UTF_8);
            return splitBySpace(raw);
        }

        String[] getPrefix(String code) {
            for (int len = code.length() - 1; len >= 1; len--) {
                String[] value = get(code.substring(0, len));
                if (value != null) return value;
            }
            return null;
        }
    }

    private static volatile FlatDict dict;

    // ---- 单帧缓存：豆包常对同一编码反复重发快照，避免每次重新解串/分配 ----
    private static volatile FlatDict cacheDict;
    private static volatile String cacheCode = "";
    private static volatile String[] cacheMine;
    private static volatile boolean cacheExact;

    /** 一帧画面：原子保存当前编码、简单鹤合并列表及豆包原生首选。 */
    private static final class Paint {
        final String code;
        final String[] shown;
        final int own;
        /** 简单鹤候选在 shown 里的起始下标（四码单字让位时为 1）。 */
        final int ownStart;
        final String engineFirst;

        Paint(String code, String[] shown, int own, int ownStart, String engineFirst) {
            this.code = code;
            this.shown = shown;
            this.own = own;
            this.ownStart = ownStart;
            this.engineFirst = engineFirst;
        }

        String first() {
            return shown[0];
        }
    }

    private static volatile Paint lastPaint;

    /** 本次点击待对齐：豆包会给出的词 → 用户看到的那一格。 */
    private static volatile String clickOrigin = "";
    private static volatile String clickTarget = "";
    private static volatile long clickAt;
    private static volatile boolean spaceArmed;
    private static volatile long spaceAt;
    private static volatile int lastMode = -1;

    // ---- 快照新鲜度：防止"打完新码、候选栏还没刷新就按空格"上屏上一码的词 ----
    /** 最近一次 setComposingText 写入的编码串（豆包实际接受的输入）。 */
    private static volatile String lastComposing = "";
    private static volatile long composingAt;
    /** 最近一帧快照的时间，用于诊断"空格时快照有多旧"。 */
    private static volatile long snapshotAt;
    /** 保护窗口：输入变化后多久内认为快照可能落后；0 表示关闭该保护。 */
    private static volatile long cfgStaleGuardMs = 800L;

    // ---- 点击判定打点（排查"单击被当成长按"） ----
    /** 按下时刻（onCandidateBarItemButtonDown 捕获），0 表示没捕获到 DOWN。 */
    private static volatile long lastDownAt;
    /** 系统长按阈值，来自 ViewConfiguration，受过无障碍"按住延迟"等设置影响。 */
    private static volatile int longPressTimeout = -1;
    /** 本帧候选的 ID / 类型数组（与豆包实际收到的那份一致），用于日志。 */
    private static volatile int[] lastIds;
    private static volatile int[] lastTypes;

    /** 分段选词态：点击候选后若未上屏且剩余编码缩短，说明豆包正处于长句/分段选词，后续尾段交还豆包。 */
    private static volatile int lastSnapshotCodeLen;
    private static volatile boolean pendingPartialClick;
    private static volatile int clickedCodeLen;
    private static volatile boolean inPartialSelection;

    private static final Set<String> longSamples = new HashSet<>();
    private static Field asrFlag;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || !TARGET.equals(lp.packageName)) return;
        // 仅在豆包输入法主进程挂载，避免子进程重复加载词库
        if (lp.processName != null && !TARGET.equals(lp.processName)) return;

        HeLog.initAndReport("INIT");
        loadConfig();
        HeLog.f("INIT", "简单鹤音形挂载 3.7 | 进程=" + lp.processName
                + " 开关=" + (cfgEnabled ? "ON" : "OFF")
                + " 全塞=" + (cfgMergeAll ? "ON" : "OFF")
                + " 上限=" + cfgMaxTotal
                + " 点击对齐=" + (cfgClickFix ? "ON" : "OFF")
                + " 空格替换=" + (cfgSpaceOverride ? "ON" : "OFF"));

        try {
            longPressTimeout = ViewConfiguration.getLongPressTimeout();
            HeLog.f("INIT", "系统长按阈值=" + longPressTimeout + "ms（无障碍「按住延迟」等设置会影响它）");
        } catch (Throwable t) {
            HeLog.f("ERR", "读取长按阈值失败: " + t);
        }

        if (!cfgEnabled) {
            HeLog.f("INIT", "总开关关闭，未安装任何 Hook");
            return;
        }

        startDictLoader();

        try {
            Class<?> keyboard = Class.forName(KEYBOARD_JNI, false, lp.classLoader);
            hookCandidateBar(keyboard);
            hookSpaceKey(keyboard);
            hookDoCommit(keyboard);
            hookCandidateTouch(keyboard);
            initAsrFlag(keyboard);
            HeLog.f("INIT", "Hook 安装完成");
        } catch (Throwable t) {
            HeLog.f("ERR", "定位 KeyboardJni 失败: " + t);
        }

        hookCommitText(lp.classLoader);
        installTypefaceCache(lp.classLoader);
        installSwipeDown(lp.classLoader);
    }

    // =====================================================================
    // 配置
    // =====================================================================

    private static void loadConfig() {
        Map<String, String> conf = new HashMap<>();
        for (String line : readAllLines(CONFIG_FILE)) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            conf.put(line.substring(0, eq).trim().toLowerCase(),
                    line.substring(eq + 1).trim().toLowerCase());
        }

        String legacySwitch = firstLine(SWITCH_FILE);
        if (legacySwitch != null && "0".equals(legacySwitch)) cfgEnabled = false;
        if ("0".equals(conf.get("enable"))) cfgEnabled = false;
        if ("1".equals(conf.get("enable"))) cfgEnabled = true;

        String legacyMode = firstLine(MODE_FILE);
        if (legacyMode != null) {
            HeLog.f("INIT", "检测到 jdh_mode=" + legacyMode + "（以快照输入模式为准，此处仅记录）");
        }

        cfgMergeAll = bool(conf.get("merge_all"), cfgMergeAll);
        cfgMergePrefix = bool(conf.get("merge_prefix"), cfgMergePrefix);
        cfgClickFix = bool(conf.get("click_fix"), cfgClickFix);
        cfgSpaceOverride = bool(conf.get("space_override"), cfgSpaceOverride);
        cfgDebug = bool(conf.get("debug"), cfgDebug);
        cfgMinExactLen = clampInt(conf.get("min_exact_len"), cfgMinExactLen, 1, 4);
        cfgMaxTotal = clampInt(conf.get("max_total"), cfgMaxTotal, 9, 60);
        cfgSpaceTtlMs = clampLong(conf.get("space_ttl_ms"), cfgSpaceTtlMs, 200, 5000);
        cfgClickTtlMs = clampLong(conf.get("click_ttl_ms"), cfgClickTtlMs, 200, 5000);
        cfgStaleGuardMs = clampLong(conf.get("stale_guard_ms"), cfgStaleGuardMs, 0, 5000);
        cfgTypefaceCache = bool(conf.get("typeface_cache"), cfgTypefaceCache);
        cfgSwipeDown = bool(conf.get("swipe_down"), cfgSwipeDown);
        cfgSwipeLabel = bool(conf.get("swipe_label"), cfgSwipeLabel);
        cfgSwipeThresholdDp = clampFloat(conf.get("swipe_down_threshold"), cfgSwipeThresholdDp, 8f, 120f);
    }

    private static float clampFloat(String value, float fallback, float min, float max) {
        if (value == null) return fallback;
        try {
            float parsed = Float.parseFloat(value);
            return Math.max(min, Math.min(max, parsed));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static boolean bool(String value, boolean fallback) {
        if (value == null) return fallback;
        return "1".equals(value) || "true".equals(value) || "on".equals(value);
    }

    private static int clampInt(String value, int fallback, int min, int max) {
        if (value == null) return fallback;
        try {
            int parsed = Integer.parseInt(value);
            return Math.max(min, Math.min(max, parsed));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long clampLong(String value, long fallback, long min, long max) {
        if (value == null) return fallback;
        try {
            long parsed = Long.parseLong(value);
            return Math.max(min, Math.min(max, parsed));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // =====================================================================
    // 扁平词库加载
    // =====================================================================

    private static void startDictLoader() {
        Thread loader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long t0 = System.currentTimeMillis();
                    InputStream input = openDict();
                    if (input == null) {
                        HeLog.f("ERR", "词库打开失败，全程放行");
                        return;
                    }
                    FlatDict loaded = parseFlat(input);
                    dict = loaded;
                    long cost = System.currentTimeMillis() - t0;
                    HeLog.f("INIT", "词库就绪 " + loaded.size() + " 码，最大码长=" + loaded.maxCodeLen
                            + "，池=" + (loaded.pool.length / 1024) + "KB，耗时=" + cost + "ms");
                } catch (Throwable t) {
                    HeLog.f("ERR", "词库加载异常: " + t);
                }
            }
        }, "jdh-dict");
        loader.setDaemon(true);
        loader.setPriority(Thread.MIN_PRIORITY);
        loader.start();
    }

    /**
     * 是否是汉字单字（不含多字词、不含符号）。
     * 四码时只要简单鹤首选是单字，不论常用还是生僻，一律让位到第 2 位：
     * 手机上四码打单词远多于单个字，固定位次比"猜它常不常用"更省心。
     */
    private static boolean isHanChar(String w) {
        // 必须按 code point 判断：扩展 B 区及以上的汉字（如 𫵷 U+2BD77）
        // 在 Java 里一个字符占 2 个 char，String.length() 会是 2。
        // 早先写成 length()!=1 直接 return false，导致这类字的码永远不触发让位。
        if (w == null || w.isEmpty()) return false;
        if (w.codePointCount(0, w.length()) != 1) return false;
        int c = w.codePointAt(0);
        return (c >= 0x3400 && c <= 0x4DBF)      // 扩展 A
                || (c >= 0x4E00 && c <= 0x9FFF)  // 基本区
                || (c >= 0xF900 && c <= 0xFAFF)  // 兼容汉字
                || (c >= 0x20000 && c <= 0x323AF); // 扩展 B–H
    }

    private static InputStream openAsset(String asset) {
        try {
            ClassLoader cl = HeEntry.class.getClassLoader();
            if (cl != null) {
                InputStream in = cl.getResourceAsStream(asset);
                if (in != null) return in;
            }
        } catch (Throwable ignored) {
        }
        try {
            java.security.ProtectionDomain domain = HeEntry.class.getProtectionDomain();
            java.security.CodeSource source = domain != null ? domain.getCodeSource() : null;
            if (source != null && source.getLocation() != null) {
                File apk = new File(source.getLocation().toURI());
                if (apk.isFile()) {
                    java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk);
                    java.util.zip.ZipEntry e = zip.getEntry(asset);
                    if (e != null) {
                        final java.util.zip.ZipFile z = zip;
                        return new java.io.FilterInputStream(zip.getInputStream(e)) {
                            @Override
                            public void close() throws java.io.IOException {
                                try { super.close(); } finally { z.close(); }
                            }
                        };
                    }
                    zip.close();
                }
            }
        } catch (Throwable ignored) {
        }
        String[] dirs = {"/data/app", "/data/app-lib", "/mnt/asec"};
        for (String dir : dirs) {
            File[] apps = new File(dir).listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.getName().contains(MODULE_PKG)) continue;
                File apk = app.isDirectory() ? new File(app, "base.apk") : app;
                if (!apk.isFile()) continue;
                try {
                    java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk);
                    java.util.zip.ZipEntry e = zip.getEntry(asset);
                    if (e != null) {
                        final java.util.zip.ZipFile z = zip;
                        return new java.io.FilterInputStream(zip.getInputStream(e)) {
                            @Override
                            public void close() throws java.io.IOException {
                                try { super.close(); } finally { z.close(); }
                            }
                        };
                    }
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static InputStream openDict() {
        try {
            ClassLoader cl = HeEntry.class.getClassLoader();
            if (cl != null) {
                InputStream input = cl.getResourceAsStream(DICT_ASSET);
                if (input != null) {
                    HeLog.f("INIT", "词库来源=classpath");
                    return input;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            java.security.ProtectionDomain domain = HeEntry.class.getProtectionDomain();
            java.security.CodeSource source = domain != null ? domain.getCodeSource() : null;
            if (source != null && source.getLocation() != null) {
                File apk = new File(source.getLocation().toURI());
                if (apk.isFile()) {
                    InputStream stream = openEntryFromApk(apk);
                    if (stream != null) return stream;
                }
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "读取模块 APK 失败: " + t);
        }

        String[] directories = {"/data/app", "/data/app-lib", "/mnt/asec"};
        for (String directory : directories) {
            File[] apps = new File(directory).listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.getName().contains(MODULE_PKG)) continue;
                File apk = app.isDirectory() ? new File(app, "base.apk") : app;
                if (!apk.isFile()) continue;
                try {
                    InputStream stream = openEntryFromApk(apk);
                    if (stream != null) return stream;
                } catch (Throwable t) {
                    HeLog.f("ERR", "读取 " + apk.getName() + " 失败: " + t);
                }
            }
        }
        return null;
    }

    private static InputStream openEntryFromApk(File apk) throws IOException {
        final ZipFile zip = new ZipFile(apk);
        ZipEntry entry = zip.getEntry(DICT_ASSET);
        if (entry == null) {
            zip.close();
            return null;
        }
        HeLog.f("INIT", "词库来源=" + apk.getAbsolutePath());
        return new FilterInputStream(zip.getInputStream(entry)) {
            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } finally {
                    zip.close();
                }
            }
        };
    }

    /**
     * 将 1~6 位小写字母编码无损压入 30-bit 正整数（每字符 5 bit: 'a'->1..'z'->26）。
     * 不同长度高位不全相同，绝不碰撞。
     */
    private static int packCode(String code) {
        int len = code.length();
        if (len <= 0 || len > 6) return -1;
        int pack = 0;
        for (int i = 0; i < len; i++) {
            char c = code.charAt(i);
            if (c < 'a' || c > 'z') return -1;
            pack = (pack << 5) | (c - 'a' + 1);
        }
        return pack;
    }

    private static FlatDict parseFlat(InputStream input) throws Exception {
        int cap = 140000;
        long[] keyIdx = new long[cap]; // 高 32 bit: packKey, 低 32 bit: 原始行序号
        long[] rawMeta = new long[cap];
        int count = 0;
        int maxLen = 4;

        ByteArrayOutputStream poolOut = new ByteArrayOutputStream(2000000);
        StringBuilder filtered = new StringBuilder(64);

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8), 32768)) {
            String line;
            while ((line = reader.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab + 1 >= line.length()) continue;
                int key = packCodeRange(line, 0, tab);
                if (key < 0) continue;
                if (tab > maxLen) maxLen = tab;

                String value = cleanWords(line, tab + 1, filtered);
                if (value == null) continue;

                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                if (bytes.length == 0 || bytes.length > 0xFFFFF) continue;

                int start = poolOut.size();
                poolOut.write(bytes);

                if (count == cap) {
                    cap = cap + (cap >>> 1);
                    keyIdx = Arrays.copyOf(keyIdx, cap);
                    rawMeta = Arrays.copyOf(rawMeta, cap);
                }
                keyIdx[count] = (((long) key) << 32) | (count & 0xFFFFFFFFL);
                rawMeta[count] = (((long) start) << 20) | (bytes.length & 0xFFFFFL);
                count++;
            }
        }

        Arrays.sort(keyIdx, 0, count);

        int[] keys = new int[count];
        long[] meta = new long[count];
        int unique = 0;
        for (int i = 0; i < count; i++) {
            int k = (int) (keyIdx[i] >>> 32);
            int orig = (int) keyIdx[i];
            if (unique > 0 && keys[unique - 1] == k) {
                // 重复编码保留后出现的（因低 32 bit 序号递增，靠后即文件后行）
                meta[unique - 1] = rawMeta[orig];
            } else {
                keys[unique] = k;
                meta[unique] = rawMeta[orig];
                unique++;
            }
        }

        if (unique < count) {
            keys = Arrays.copyOf(keys, unique);
            meta = Arrays.copyOf(meta, unique);
        }
        return new FlatDict(keys, meta, poolOut.toByteArray(), maxLen);
    }

    private static int packCodeRange(String line, int start, int end) {
        int len = end - start;
        if (len <= 0 || len > 6) return -1;
        int pack = 0;
        for (int i = start; i < end; i++) {
            char c = line.charAt(i);
            if (c < 'a' || c > 'z') return -1;
            pack = (pack << 5) | (c - 'a' + 1);
        }
        return pack;
    }

    private static String cleanWords(String line, int start, StringBuilder sb) {
        int len = line.length();
        if (start >= len) return null;
        // 快路径：不含特殊占位词且无连续空格时直接截取
        if (line.indexOf("手写找字", start) < 0 && line.indexOf("  ", start) < 0
                && line.charAt(start) != ' ' && line.charAt(len - 1) != ' ') {
            return line.substring(start);
        }
        sb.setLength(0);
        int pos = start;
        while (pos < len) {
            int sp = line.indexOf(' ', pos);
            int end = sp >= 0 ? sp : len;
            if (end > pos) {
                String word = line.substring(pos, end);
                if (!"手写找字".equals(word)) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(word);
                }
            }
            if (sp < 0) break;
            pos = sp + 1;
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String[] splitBySpace(String raw) {
        int firstSp = raw.indexOf(' ');
        if (firstSp < 0) {
            return new String[]{raw};
        }
        int count = 2;
        int pos = firstSp + 1;
        while ((pos = raw.indexOf(' ', pos)) >= 0) {
            count++;
            pos++;
        }
        String[] out = new String[count];
        int idx = 0;
        int start = 0;
        while (idx < count - 1) {
            int sp = raw.indexOf(' ', start);
            out[idx++] = raw.substring(start, sp);
            start = sp + 1;
        }
        out[idx] = raw.substring(start);
        return out;
    }

    // =====================================================================
    // 候选栏：全塞
    // =====================================================================

    private static void hookCandidateBar(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "notifyCandidateBarSnapshot", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onSnapshot(param.args);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "候选栏处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "候选栏 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "候选栏 Hook 失败: " + t);
        }
    }

    private static void onSnapshot(Object[] args) {
        snapshotAt = System.currentTimeMillis();
        if (args == null || args.length <= ARG_MODE) {
            resetPartialSelection();
            clearExact();
            return;
        }

        Object modeObj = args[ARG_MODE];
        if (!(modeObj instanceof Integer)) {
            resetPartialSelection();
            clearExact();
            return;
        }
        lastMode = (Integer) modeObj;
        if (lastMode != MODE_DOUBLE_SPELL) {
            resetPartialSelection();
            clearExact();
            return;
        }

        String code = args[ARG_CODE] instanceof CharSequence ? args[ARG_CODE].toString() : "";
        if (code.isEmpty() || !isTypingCode(code)) {
            resetPartialSelection();
            clearExact();
            return;
        }

        String[] words = args[ARG_WORDS] instanceof String[] ? (String[]) args[ARG_WORDS] : null;
        if (words == null || words.length == 0) {
            resetPartialSelection();
            clearExact();
            return;
        }

        // 点击候选后若未触发上屏且编码变短，判定为分段选词（如长句选完前半段后的剩余尾段），全程交还豆包
        if (pendingPartialClick) {
            if (code.length() < clickedCodeLen) {
                inPartialSelection = true;
                pendingPartialClick = false;
                if (cfgDebug) {
                    HeLog.throttled("PARTIAL", "进入分段选词，剩余编码=" + code + "，交还豆包");
                }
            } else if (code.length() > clickedCodeLen) {
                pendingPartialClick = false;
            }
        }
        lastSnapshotCodeLen = code.length();

        if (inPartialSelection) {
            clearExact();
            return;
        }

        FlatDict currentDict = dict;
        if (currentDict == null) {
            clearExact();
            return;
        }

        if (code.length() > currentDict.maxCodeLen) {
            clearExact();
            if (cfgDebug) probeLong(code);
            return;
        }

        int[] ids = args[ARG_IDS] instanceof int[] ? (int[]) args[ARG_IDS] : null;
        int[] types = args[ARG_TYPES] instanceof int[] ? (int[]) args[ARG_TYPES] : null;

        String[] mine;
        boolean exact;
        if (currentDict == cacheDict && code.equals(cacheCode) && cacheMine != null) {
            mine = cacheMine;
            exact = cacheExact;
        } else {
            mine = currentDict.get(code);
            exact = mine != null;
            if (!exact) {
                if (!cfgMergePrefix) {
                    clearExact();
                    return;
                }
                mine = currentDict.getPrefix(code);
                if (mine == null) {
                    clearExact();
                    return;
                }
            } else if (code.length() < cfgMinExactLen) {
                clearExact();
                return;
            }
            cacheDict = currentDict;
            cacheCode = code;
            cacheMine = mine;
            cacheExact = exact;
        }

        merge(args, code, words, mine, ids, types, exact);
    }

    private static void merge(Object[] args, String code, String[] words, String[] mine,
                              int[] ids, int[] types, boolean exact) {
        int maxTotal = cfgMaxTotal;
        int own = Math.min(mine.length, maxTotal);
        if (own == 0) {
            clearExact();
            return;
        }

        // 编码切换时清掉上一帧残留的点击与空格状态，避免 TTL 内跨码串味
        Paint prev = lastPaint;
        if (prev == null || !code.equals(prev.code)) {
            clickOrigin = "";
            clickTarget = "";
            spaceArmed = false;
        }

        // 四码单字让位：简单鹤首选是汉字单字时，豆包首选占第 1 位，该字固定排第 2。
        // 不分常用/生僻——位置统一，不必再判断它常不常用。词与符号仍然占第 1 位。
        boolean demote = false;
        String mineFirst = mine[0];
        if (code.length() == 4 && isHanChar(mineFirst)
                && words.length > 0 && words[0] != null && !words[0].isEmpty()
                && !words[0].equals(mineFirst)) {
            demote = true;
        }

        int cap = Math.min(maxTotal, own + words.length);
        String[] buf = new String[cap];
        int[] origIdx = new int[cap];
        int total = 0;
        int wordFrom = 0;
        if (demote) {
            buf[total] = words[0];
            origIdx[total] = 0;
            total++;
            wordFrom = 1;
        }
        System.arraycopy(mine, 0, buf, total, own);
        Arrays.fill(origIdx, total, total + own, -1);
        int ownStart = total;
        total += own;

        for (int j = wordFrom; j < words.length; j++) {
            if (total >= cap) break;
            String word = words[j];
            if (word == null || word.isEmpty()) continue;
            if (containsWord(buf, total, word)) continue;
            buf[total] = word;
            origIdx[total] = j;
            total++;
        }

        String engineFirst = words[0] != null ? words[0] : "";
        String[] shown = total == buf.length ? buf : Arrays.copyOf(buf, total);

        // 注入格借用哪个候选的 ID/类型：优先"第一个词类型候选"，而不是末位。
        // 末位可能是推荐图标表情、用户词或工具项，借来会让豆包把这一格当成"操作项"而不是可上屏的词。
        int seed = 0;
        if (ids != null && types != null) {
            int limit = Math.min(types.length, words.length);
            seed = -1;
            for (int i = 0; i < limit; i++) {
                if (types[i] == 1) {
                    seed = i;
                    break;
                }
            }
            if (seed < 0) seed = 0;
        }

        if (cfgMergeAll && shown.length != words.length && ids != null && types != null) {
            resizeArrays(args, shown, words.length, ids, types, seed);
        } else {
            for (int i = 0; i < words.length; i++) {
                words[i] = i < shown.length ? shown[i] : "";
            }
        }
        syncAuxArray(args, ARG_AUX_1, origIdx, shown.length);
        syncAuxArray(args, ARG_AUX_2, origIdx, shown.length);

        lastIds = args[ARG_IDS] instanceof int[] ? (int[]) args[ARG_IDS] : null;
        lastTypes = args[ARG_TYPES] instanceof int[] ? (int[]) args[ARG_TYPES] : null;
        lastPaint = new Paint(code, shown, own, ownStart, engineFirst);

        if (cfgDebug && exact) {
            if (demote) HeLog.throttled("DEMOTE", "编码=" + code + " 单字[" + mineFirst + "]让位，豆包首选[" + words[0] + "]在前");
            HeLog.throttled("EXACT", "[全塞]编码=" + code + " 简单鹤" + own + "格 + 豆包"
                    + (shown.length - own) + "格 = " + shown.length
                    + " 注入格种子=格" + seed);
        }
    }

    private static boolean containsWord(String[] arr, int count, String target) {
        for (int i = 0; i < count; i++) {
            if (target.equals(arr[i])) return true;
        }
        return false;
    }

    /**
     * 按合并后的精确下标映射辅助串：简单鹤自有格置 null（回退为词本身），
     * 豆包顺延格按去重后的原始下标取值，避免跳过重复词导致辅助提示错位。
     */
    private static void syncAuxArray(Object[] args, int argIdx, int[] origIdx, int total) {
        if (args.length <= argIdx || !(args[argIdx] instanceof String[])) return;
        String[] src = (String[]) args[argIdx];
        if (src.length == 0) return;
        String[] copy = new String[total];
        for (int i = 0; i < total; i++) {
            int j = origIdx[i];
            if (j >= 0 && j < src.length) {
                copy[i] = src[j];
            }
        }
        args[argIdx] = copy;
    }

    /**
     * 词数组换成等长副本，同步扩缩候选 ID / 类型 / 偏移数组。
     * 扩展时注入格借用 seed 格的 ID/类型（默认第一个"词"类型候选），
     * 偏移数组仍复制末值让"子候选展开"分支退化为空；收窄时截断尾部避免空白格。
     */
    private static void resizeArrays(Object[] args, String[] shown, int base, int[] ids, int[] types, int seed) {
        int size = shown.length;
        args[ARG_WORDS] = shown;

        int seedIdx = 0;
        if (base > 0 && ids.length > 0 && types.length > 0) {
            seedIdx = Math.max(0, Math.min(seed, Math.min(base - 1, Math.min(ids.length, types.length) - 1)));
        }
        int copyLen = Math.min(base, size);

        int[] newIds = new int[size];
        System.arraycopy(ids, 0, newIds, 0, copyLen);
        if (size > base) {
            int fillId = ids.length > 0 ? ids[seedIdx] : 0;
            Arrays.fill(newIds, base, size, fillId);
        }
        args[ARG_IDS] = newIds;

        int[] newTypes = new int[size];
        System.arraycopy(types, 0, newTypes, 0, copyLen);
        if (size > base) {
            int fillType = types.length > 0 ? types[seedIdx] : 1;
            Arrays.fill(newTypes, base, size, fillType);
        }
        args[ARG_TYPES] = newTypes;

        if (args.length > ARG_OFFSETS && args[ARG_OFFSETS] instanceof int[]) {
            int[] offsets = (int[]) args[ARG_OFFSETS];
            if (offsets.length == base + 1) {
                int[] newOffsets = new int[size + 1];
                int offCopy = Math.min(offsets.length, newOffsets.length);
                System.arraycopy(offsets, 0, newOffsets, 0, offCopy);
                if (newOffsets.length > offsets.length) {
                    int last = offsets[offsets.length - 1];
                    Arrays.fill(newOffsets, offsets.length, newOffsets.length, last);
                }
                args[ARG_OFFSETS] = newOffsets;
            } else {
                args[ARG_OFFSETS] = null;
                if (cfgDebug) {
                    HeLog.throttled("WARN", "偏移数组长度 " + offsets.length + " ≠ " + (base + 1) + "，置空兜底");
                }
            }
        }
    }

    private static boolean isTypingCode(String code) {
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c >= 'a' && c <= 'z') continue;
            if (c == '\'') continue;
            return false;
        }
        return true;
    }

    /**
     * 彻底放手：清空当前编码状态 <b>以及画面快照</b>。
     */
    private static void clearExact() {
        lastPaint = null;
        clickOrigin = "";
        clickTarget = "";
        spaceArmed = false;
        lastIds = null;
        lastTypes = null;
    }

    private static void resetPartialSelection() {
        inPartialSelection = false;
        pendingPartialClick = false;
        clickedCodeLen = 0;
        lastSnapshotCodeLen = 0;
    }

    private static void probeLong(String code) {
        if (longSamples.size() >= 60 || !longSamples.add(code)) return;
        StringBuilder parts = new StringBuilder();
        for (int i = 0; i < code.length(); i += 2) {
            if (parts.length() > 0) parts.append('|');
            parts.append(code, i, Math.min(code.length(), i + 2));
        }
        HeLog.f("LONGSKIP", "编码=" + code + " 长度=" + code.length()
                + " 双拼切分=" + parts + "，交还豆包");
    }

    // =====================================================================
    // 点击：记下"被点那一格显示的是什么"
    // =====================================================================

    private static void hookCandidateTouch(Class<?> keyboard) {
        Method up = findMethod(keyboard, "onCandidateBarItemButtonUp",
                int.class, int.class, int.class,
                String.class, String.class, String.class, String.class,
                int.class, int.class, boolean.class, boolean.class);
        if (up != null) {
            XposedBridge.hookMethod(up, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onCandidateUp(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "点击处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "候选点击 Hook 已安装");
        } else {
            HeLog.f("ERR", "未找到 onCandidateBarItemButtonUp");
        }

        Method down = findMethod(keyboard, "onCandidateBarItemButtonDown",
                int.class, int.class, int.class,
                String.class, String.class, String.class, String.class,
                boolean.class, boolean.class);
        if (down != null) {
            XposedBridge.hookMethod(down, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    lastDownAt = System.currentTimeMillis();
                    spaceArmed = false;
                }
            });
        }
    }

    /**
     * 实测参数语义（来自真机日志）：
     * {@code [1]} 与 {@code [2]} = 被点格子的索引，{@code [3]} = 豆包引擎自己的词，
     * {@code [5]} = 当前编码。用索引直接取画面，不靠词去猜。
     */
    private static void onCandidateUp(XC_MethodHook.MethodHookParam param) {
        spaceArmed = false;

        Object[] args = param.args;
        if (args == null || args.length < 7) return;

        int index = args[1] instanceof Integer ? (Integer) args[1] : -1;
        String engineWord = args[3] instanceof String ? (String) args[3] : "";
        String code = args[5] instanceof String ? (String) args[5] : "";

        if (cfgDebug) {
            long now = System.currentTimeMillis();
            long held = lastDownAt > 0 ? now - lastDownAt : -1;
            int[] ids = lastIds;
            int[] types = lastTypes;
            String idText = (ids != null && index >= 0 && index < ids.length) ? String.valueOf(ids[index]) : "未记录";
            String typeText = (types != null && index >= 0 && index < types.length) ? String.valueOf(types[index]) : "未记录";
            boolean overThreshold = held >= 0 && longPressTimeout > 0 && held >= longPressTimeout;
            HeLog.f("TAP", "编码=" + code + " 格" + index
                    + " 按住=" + (held < 0 ? "DOWN未捕获" : held + "ms")
                    + " 阈值=" + longPressTimeout + "ms"
                    + " id=" + idText + " type=" + typeText
                    + (overThreshold ? " ← 已超阈值，豆包会当长按处理" : ""));
        }

        int baseLen = !code.isEmpty() ? code.length() : lastSnapshotCodeLen;
        if (baseLen > 0) {
            clickedCodeLen = baseLen;
            pendingPartialClick = true;
        }

        Paint paint = lastPaint;
        if (paint == null || index < 0 || index >= paint.shown.length) {
            return;
        }

        if (code.isEmpty() || !code.equals(paint.code)) {
            if (cfgDebug) {
                HeLog.throttled("CLICKUP", "编码=" + code + " 与画面[" + paint.code + "]不符，不干预");
            }
            return;
        }

        String shownWord = paint.shown[index];
        if (shownWord == null || shownWord.isEmpty() || shownWord.equals(engineWord)) {
            if (cfgDebug) {
                HeLog.throttled("CLICKUP", "编码=" + code + " 格" + index + " 显示与引擎一致[" + shownWord + "]，不干预");
            }
            return;
        }

        clickOrigin = engineWord;
        clickTarget = shownWord;
        clickAt = System.currentTimeMillis();
        if (cfgDebug) {
            HeLog.f("CLICK", "编码=" + code + " 格" + index + " 显示[" + shownWord
                    + "] 引擎[" + engineWord + "]");
        }
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 最后一道闸：豆包真正落到输入框的文本只有这里一个出口。
     * 若它给的还是引擎词，就换成用户看到的那一格。
     */
    private static void hookCommitText(ClassLoader loader) {
        try {
            Class<?> wrapper = Class.forName(IC_WRAPPER, false, loader);
            Method commit = wrapper.getDeclaredMethod("commitText", CharSequence.class, int.class);
            XposedBridge.hookMethod(commit, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject instanceof InputConnection) {
                            lastIc = (InputConnection) param.thisObject;
                        }
                        onCommitText(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "commitText 处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "commitText Hook 已安装（上屏最后一道闸）");
        } catch (Throwable t) {
            HeLog.f("ERR", "commitText Hook 失败: " + t);
        }

        // 记录实际写入的编码串，用于判断候选快照是否落后于输入
        try {
            Class<?> target = null;
            try {
                target = Class.forName(IC_WRAPPER, false, loader);
            } catch (Throwable ignored) {
            }
            if (target == null) target = Class.forName("android.view.inputmethod.InputConnectionWrapper", false, loader);
            Method compose = null;
            try {
                compose = target.getDeclaredMethod("setComposingText", CharSequence.class, int.class);
            } catch (Throwable ignored) {
            }
            if (compose == null) {
                Class<?> base = Class.forName("android.view.inputmethod.InputConnectionWrapper", false, loader);
                compose = base.getDeclaredMethod("setComposingText", CharSequence.class, int.class);
            }
            XposedBridge.hookMethod(compose, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object a0 = param.args.length > 0 ? param.args[0] : null;
                        lastComposing = a0 instanceof CharSequence ? a0.toString() : "";
                        composingAt = System.currentTimeMillis();
                    } catch (Throwable ignored) {
                    }
                }
            });
            HeLog.f("INIT", "setComposingText Hook 已安装（快照新鲜度）");
        } catch (Throwable t) {
            HeLog.f("ERR", "setComposingText Hook 失败: " + t);
        }
    }

    private static void onCommitText(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 2) return;
        if (!(args[0] instanceof CharSequence)) return;

        resetPartialSelection();
        long now = System.currentTimeMillis();
        String text = args[0].toString();

        // ① 点击对齐（兜底，不限制必须含汉字，兼容引擎给出纯字母/符号词的场景）
        String target = clickTarget;
        if (cfgClickFix && target != null && !target.isEmpty()) {
            if (now - clickAt > cfgClickTtlMs) {
                clickTarget = "";
                clickOrigin = "";
            } else if (text.equals(target)) {
                clickTarget = "";
                clickOrigin = "";
                return;
            } else if (text.equals(clickOrigin)) {
                args[0] = target;
                clickTarget = "";
                clickOrigin = "";
                if (cfgDebug) HeLog.f("CLICKFIX", "上屏 " + text + " -> " + target + "（对齐候选栏显示）");
                return;
            } else if (cfgDebug) {
                HeLog.f("CLICKMISS", "点击后上屏[" + text + "]，与显示[" + target + "]/引擎[" + clickOrigin + "]都不符");
            }
        }

        // ② 空格兜底：若豆包对纯字母/符号候选跳过 DoCommit 直接走 commitText
        if (cfgSpaceOverride && spaceArmed) {
            spaceArmed = false;
            if (now - spaceAt > cfgSpaceTtlMs) return;
            Paint paint = lastPaint;
            if (paint == null || paint.shown.length == 0) return;
            String first = paint.first();
            if (first == null || first.isEmpty() || text.equals(first)) return;
            if (shouldSpaceReplace(text, paint.engineFirst, paint.code)) {
                args[0] = first;
                if (cfgDebug) HeLog.f("SPACEPUT", "编码=" + paint.code + " 空格(commitText) " + text + " -> " + first);
            }
        }
    }

    // =====================================================================
    // MIUI 字体回退缓存
    // =====================================================================

    /**
     * miui.util.TypefaceHelper 的 fallback 缓存是坏的：它把「自己新建的字体」存进
     * sFontMap，却拿「调用方传进来的原字体」去比较，两者永不相等，于是每次都重建
     * FontCollection（百毫秒级，且持类锁）。这里按「入参实例 + 字重」补一层有效缓存。
     */
    private static void installTypefaceCache(ClassLoader loader) {
        if (!cfgTypefaceCache) {
            HeLog.f("INIT", "字体回退缓存=OFF（配置 typeface_cache=0）");
            return;
        }
        Class<?> helper;
        try {
            helper = Class.forName("miui.util.TypefaceHelper", false, loader);
        } catch (Throwable t) {
            HeLog.f("INIT", "未找到 miui.util.TypefaceHelper，跳过字体回退缓存");
            return;
        }

        try {
            XposedBridge.hookAllMethods(helper, "checkFallbackFont", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object in = firstArg(param);
                    if (in == null) return;
                    TfCacheEntry entry = tfLookup("c", in, tfWeight(in));
                    if (entry != null && entry.matches(in)) {
                        tfHit();
                        param.setResult(entry.out);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    Object in = firstArg(param);
                    if (in == null) return;
                    tfStore("c", in, tfWeight(in), param.getResult());
                }
            });
            HeLog.f("INIT", "已挂 checkFallbackFont 缓存");
        } catch (Throwable t) {
            HeLog.f("ERR", "hook checkFallbackFont 失败: " + t);
        }

        try {
            XposedBridge.hookAllMethods(helper, "createTypeface", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object in = firstArg(param);
                    if (in == null) return;
                    int style = intArg(param, 1);
                    TfCacheEntry entry = tfLookup("t", in, style);
                    if (entry != null && entry.matches(in)) {
                        tfHit();
                        param.setResult(entry.out);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    Object in = firstArg(param);
                    Object out = param.getResult();
                    if (in == null || out == null) return;
                    tfStore("t", in, intArg(param, 1), out);
                }
            });
            HeLog.f("INIT", "已挂 createTypeface 缓存");
        } catch (Throwable t) {
            HeLog.f("ERR", "hook createTypeface 失败: " + t);
        }
    }

    private static Object firstArg(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return null;
        return param.args[0];
    }

    private static int intArg(XC_MethodHook.MethodHookParam param, int index) {
        if (param.args == null || param.args.length <= index) return 0;
        Object v = param.args[index];
        return v instanceof Integer ? ((Integer) v).intValue() : 0;
    }

    private static int tfWeight(Object typeface) {
        if (!(typeface instanceof Typeface)) return 0;
        try {
            return ((Typeface) typeface).getWeight();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String tfKey(String tag, Object in, int variant) {
        return tag + "|" + System.identityHashCode(in) + "|" + variant;
    }

    private static TfCacheEntry tfLookup(String tag, Object in, int variant) {
        synchronized (TF_CACHE) {
            return TF_CACHE.get(tfKey(tag, in, variant));
        }
    }

    private static void tfStore(String tag, Object in, int variant, Object out) {
        synchronized (TF_CACHE) {
            if (TF_CACHE.size() > 96) TF_CACHE.clear();
            TF_CACHE.put(tfKey(tag, in, variant), new TfCacheEntry(in, out));
            tfCacheMiss++;
        }
    }

    private static void tfHit() {
        int hits;
        synchronized (TF_CACHE) {
            hits = ++tfCacheHits;
        }
        if (cfgDebug && hits % 200 == 0) {
            HeLog.f("TFCACHE", "命中 " + hits + " 次 / 重建 " + tfCacheMiss + " 次");
        }
    }

    private static void tfMiss() {
        synchronized (TF_CACHE) {
            tfCacheMiss++;
        }
    }

    // =====================================================================
    // 空格
    // =====================================================================

    private static void hookSpaceKey(Class<?> keyboard) {
        try {
            XposedBridge.hookAllMethods(keyboard, "DoFunctionKey", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object[] args = param.args;
                    if (args == null || args.length == 0 || !(args[0] instanceof Integer)) return;
                    int key = (Integer) args[0];
                    if (key != FN_KEY_SPACE && key != FN_KEY_STOP) return;
                    armSpace();
                }
            });
            // 1.5.8+：空格键改为独立触摸组件，上屏走 native commitForSpace /
            // commitForSpaceDoubleClick，不再经过 DoFunctionKey 的 key=3 分支。
            // 在它们调用前布防，后面 DoCommit / executeCommit 出口才能接住替换。
            // 1.5.7 没有这些方法时 findMethod 返回 null，自动跳过，保持兼容。
            Method space = findMethod(keyboard, "commitForSpace");
            if (space != null) {
                XposedBridge.hookMethod(space, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        armSpace();
                    }
                });
                HeLog.f("INIT", "空格 Hook(commitForSpace) 已安装");
            }
            Method spaceDouble = findMethod(keyboard, "commitForSpaceDoubleClick",
                    boolean.class, boolean.class);
            if (spaceDouble != null) {
                XposedBridge.hookMethod(spaceDouble, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        armSpace();
                    }
                });
                HeLog.f("INIT", "空格 Hook(commitForSpaceDoubleClick) 已安装");
            }
            HeLog.f("INIT", "空格 Hook 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "空格 Hook 失败: " + t);
        }
    }

    /** 空格上屏前布防：仅在双拼编码态、有画面快照时armed，避免误伤普通空格。 */
    private static void armSpace() {
        if (isAsrActive()) return;
        if (lastMode != MODE_DOUBLE_SPELL) return;
        Paint paint = lastPaint;
        if (paint == null || paint.shown.length == 0) return;
        if (cfgDebug) {
            long now = System.currentTimeMillis();
            HeLog.f("SPACEDIAG", "快照码=" + paint.code + " 快照龄=" + (snapshotAt > 0 ? now - snapshotAt : -1)
                    + "ms 实际输入=[" + lastComposing + "] 输入龄=" + (composingAt > 0 ? now - composingAt : -1)
                    + "ms 保护窗=" + cfgStaleGuardMs + "ms");
        }
        // 快打防串码：快照落后于真实输入时，空格交还豆包，不用过期首选上屏
        if (snapshotStale(paint, System.currentTimeMillis())) {
            if (cfgDebug) HeLog.f("SPACESTALE", "实际输入=" + lastComposing
                    + " 快照=" + paint.code + "，空格交还豆包");
            return;
        }
        spaceArmed = true;
        spaceAt = System.currentTimeMillis();
    }

    private static void initAsrFlag(Class<?> keyboard) {
        try {
            asrFlag = keyboard.getField("isAsrInput");
            HeLog.f("INIT", "语音态字段 isAsrInput 已定位");
        } catch (Throwable t) {
            asrFlag = null;
        }
    }

    private static boolean isAsrActive() {
        Field field = asrFlag;
        if (field == null) return false;
        try {
            return field.getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // =====================================================================
    // DoCommit：Java 侧记账 + 空格替换
    // =====================================================================

    private static void hookDoCommit(Class<?> keyboard) {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onDoCommit(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "上屏处理异常: " + t);
                    }
                }
            };
            Method full = findMethod(keyboard, "DoCommit",
                    String.class, int.class, String.class, String.class, String.class);
            if (full != null) {
                XposedBridge.hookMethod(full, hook);
                HeLog.f("INIT", "上屏 Hook 已安装（精确 5 参）");
            } else {
                XposedBridge.hookAllMethods(keyboard, "DoCommit", hook);
                HeLog.f("INIT", "上屏 Hook 已安装（全重载回退）");
            }

            // 1.5.8+：上屏改走 KeyboardJni.executeCommit（内部日志 [DoCommit]），
            // 不再经过 DoCommit 5 参 / InputConnectionWrapper.commitText。
            // args[0] 与旧 DoCommit 一样是提交文本，直接在此替换。
            XposedBridge.hookAllMethods(keyboard, "executeCommit", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onExecuteCommit(param);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "executeCommit 处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "上屏 Hook(executeCommit) 已安装");
        } catch (Throwable t) {
            HeLog.f("ERR", "上屏 Hook 失败: " + t);
        }
    }

    /** 1.5.8+ 的 executeCommit 上屏出口：空格替换，参数与旧 DoCommit 对齐（args[0]=提交文本）。 */
    private static void onExecuteCommit(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 1 || !(args[0] instanceof CharSequence)) return;
        String origin = args[0].toString();
        if (!cfgSpaceOverride || !spaceArmed) return;
        spaceArmed = false;
        long now = System.currentTimeMillis();
        if (now - spaceAt > cfgSpaceTtlMs) return;
        Paint paint = lastPaint;
        if (paint == null || paint.shown.length == 0) return;
        if (snapshotStale(paint, now)) return;
        String first = paint.first();
        if (first == null || first.isEmpty() || first.equals(origin)) return;
        if (!shouldSpaceReplace(origin, paint.engineFirst, paint.code)) return;
        args[0] = first;
        if (cfgDebug) HeLog.f("SPACEPUT", "编码=" + paint.code + " 空格(executeCommit) " + origin + " -> " + first);
    }

    private static void onDoCommit(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 5) return;
        if (!(args[0] instanceof CharSequence)) return;

        resetPartialSelection();
        long now = System.currentTimeMillis();

        // ① 点击：把 Java 层的提交文本/原始文本一起对齐（commitText 那边还有一道）
        String target = clickTarget;
        if (cfgClickFix && target != null && !target.isEmpty()
                && now - clickAt <= cfgClickTtlMs) {
            String origin = args[0].toString();
            if (!origin.equals(target) && origin.equals(clickOrigin)) {
                args[0] = target;
                if (args[3] instanceof CharSequence) args[3] = target;
                if (cfgDebug) HeLog.f("COMMITFIX", "记账 " + origin + " -> " + target);
            }
        }

        // ② 空格：上屏简单鹤首选
        if (!cfgSpaceOverride) {
            spaceArmed = false;
            return;
        }
        if (!spaceArmed) return;
        spaceArmed = false;
        if (now - spaceAt > cfgSpaceTtlMs) return;

        Paint paint = lastPaint;
        if (paint == null || paint.shown.length == 0) return;
        if (snapshotStale(paint, now)) return;
        String first = paint.first();
        if (first == null || first.isEmpty()) return;

        String origin = args[0].toString();
        if (origin.isEmpty() || origin.equals(first)) return;
        if (!shouldSpaceReplace(origin, paint.engineFirst, paint.code)) return;

        args[0] = first;
        if (args[3] instanceof CharSequence && ((CharSequence) args[3]).length() > 0) {
            args[3] = first;
        }
        if (cfgDebug) HeLog.f("SPACEPUT", "编码=" + paint.code + " 空格 " + origin + " -> " + first);
    }

    /**
     * 候选快照是否落后于实际输入。
     * 豆包在快速打字时会先收到新编码、候选栏却仍显示上一个编码的结果；
     * 此时按空格若照旧"上屏简单鹤首选"，就会把上一码的词塞进去。
     * 判定：最近一次 {@code setComposingText} 的内容与快照编码不一致，且发生在保护窗口内。
     */
    private static boolean snapshotStale(Paint paint, long now) {
        if (cfgStaleGuardMs <= 0 || paint == null || paint.code == null) return false;
        String comp = lastComposing;
        if (comp == null || comp.isEmpty()) return false;
        long at = composingAt;
        if (at <= 0 || now - at > cfgStaleGuardMs) return false;
        String cur = comp.trim().toLowerCase();
        if (cur.isEmpty() || !isTypingCode(cur)) return false;
        String snap = paint.code.trim().toLowerCase();
        return !cur.equals(snap);
    }

    private static boolean shouldSpaceReplace(String origin, String engineFirst, String code) {
        String trimmed = origin.trim();
        if (trimmed.isEmpty()) return false;
        if (engineFirst != null && !engineFirst.isEmpty()
                && (origin.equals(engineFirst) || trimmed.equals(engineFirst))) {
            return true;
        }
        if (code != null && !code.isEmpty() && trimmed.equalsIgnoreCase(code)) {
            return true;
        }
        return containsHan(origin);
    }

    // =====================================================================
    // 下滑手势：每个键框内、字母下方下滑，触发该键绑定的动作
    // =====================================================================
    /*
     * 豆包键盘是一个自绘 View：KeyboardView 继承 RelativeLayout，按键不是子 View，
     * 命中判定在 native（nativeTouch）。所以在 Java 层只能按布局自己算键位：
     * assets/skin/default/layout/input_kbd_pinyin26.xml 里 4 行等高，
     *   row1  Q W E R T Y U I O P     每键 width_weight=10
     *   row2  A=15, S D F G H J K=10, L=15
     *   row3  分词=15, Z X C V B N M=10, 退格=15
     * 阈值与判定照 swipe_r46 的成熟参数：默认 30dp，向下位移超过阈值且竖直占优、
     * 只对字母键生效，越阈值之后的 MOVE/UP 全部吞掉，避免字母上屏。
     */

    private static final String KEYBOARD_VIEW = "com.bytedance.android.input.keyboard.KeyboardView";
    private static final String ROW1 = "QWERTYUIOP";
    private static final String ROW2 = "ASDFGHJKL";
    private static final String ROW3 = "ZXCVBNM";

    private static volatile InputConnection lastIc;
    private static volatile ClassLoader appLoader;
    private static final Map<View, SwipeLabelView> labelOverlays = new HashMap<>();
    private static final Map<Character, Integer> probeCounts = new HashMap<>();
    private static int probeAny;
    private static int probeDraws;
    private static int probeTouches;
    private static int probeAttach;
    private static int probeTouchViews;
    private static int probeHost;
    private static volatile Object imeService;
    private static boolean hierDumped;
    private static int hierLines;
    private static float swipeDownX;
    private static float swipeDownY;
    private static char swipeKey;
    private static boolean swipeArmed;
    private static long swipeAt;

    private static void installSwipeDown(ClassLoader loader) {
        if (!cfgSwipeDown) {
            HeLog.f("INIT", "下滑手势开关关闭，未安装");
            return;
        }
        try {
            appLoader = loader;
            Class<?> kv = Class.forName(KEYBOARD_VIEW, false, loader);
            XposedBridge.hookAllMethods(kv, "onTouchEvent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (onKeyboardTouch(param)) param.setResult(Boolean.TRUE);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "下滑手势处理异常: " + t);
                    }
                }
            });
            HeLog.f("INIT", "下滑手势 Hook 已安装（threshold=" + cfgSwipeThresholdDp + "dp）pid="
                    + android.os.Process.myPid() + " proc=" + procName());
            if (cfgSwipeLabel) {
                XposedBridge.hookAllMethods(kv, "onDraw", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof View)) return;
                            View v = (View) param.thisObject;
                            if (labelOverlays.containsKey(v)) return;
                            v.post(new LabelAttachTask(v));
                        } catch (Throwable t) {
                            HeLog.f("ERR", "挂标签层异常: " + t);
                        }
                    }
                });
            }
            // 划选：native 每次挪光标都回调 onUpdateSelection，我们据此扩展选区
            try {
                Class<?> jniCls = Class.forName(KEYBOARD_JNI, false, loader);
                XposedBridge.hookAllMethods(jniCls, "onUpdateSelection", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!selectMode || param.args.length < 3) return;
                            Object a = param.args[2];
                            if (a instanceof Integer) extendSelection((Integer) a);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            } catch (Throwable t) {
                HeLog.f("ERR", "划选回调挂载失败: " + t);
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "下滑手势 Hook 失败: " + t);
        }
    }

    /** 返回 true 表示这次事件被我们吞掉，不交给 native。 */
    private static boolean onKeyboardTouch(XC_MethodHook.MethodHookParam param) {
        Object arg = param.args.length > 0 ? param.args[0] : null;
        if (!(arg instanceof MotionEvent)) return false;
        MotionEvent ev = (MotionEvent) arg;
        if (ev.getPointerCount() > 1) {
            swipeArmed = false;
            swipeKey = 0;
            return false;
        }
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            swipeDownX = ev.getX();
            swipeDownY = ev.getY();
            swipeKey = keyAt(param.thisObject, swipeDownX, swipeDownY);
            swipeArmed = false;
            swipeAt = 0L;
            HeLog.f("SWIPE", "DOWN x=" + (int) swipeDownX + " y=" + (int) swipeDownY
                    + " w=" + ((View) param.thisObject).getWidth()
                    + " h=" + ((View) param.thisObject).getHeight()
                    + " row=" + (int) (swipeDownY / (((View) param.thisObject).getHeight() / 4f))
                    + " key=" + swipeKey);
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (swipeKey == 0) return false;
            String act = actionForKey(swipeKey);
            if (act == null) return false;
            if (!swipeArmed) {
                float dy = ev.getY() - swipeDownY;
                float dx = Math.abs(ev.getX() - swipeDownX);
                float threshold = cfgSwipeThresholdDp * density();
                if (dy > threshold && dy > dx) {
                    swipeArmed = true;
                    swipeAt = System.currentTimeMillis();
                    if ("moveselect".equals(act)) {
                        cancelNative(param, ev);
                        startSelectMode(ev.getX());
                    } else {
                        cancelNative(param, ev);
                    }
                    if (cfgDebug) {
                        HeLog.f("SWIPE", "ARM key=" + swipeKey + " dy=" + (int) dy + " 阈值=" + (int) threshold);
                    }
                }
            }
            if (swipeArmed && "moveselect".equals(act)) {
                // 划选：手势完全归模块，按横向位移换算字符步进，直接拉选区
                applySelectByDx(ev.getX());
                return true;
            }
            return swipeArmed;
        }
        if (action == MotionEvent.ACTION_UP) {
            boolean handled = swipeArmed;
            char key = swipeKey;
            swipeArmed = false;
            swipeKey = 0;
            if (handled) {
                if ("moveselect".equals(actionForKey(key))) {
                    endSelectMode();
                    return true;
                }
                performSwipeAction(key);
            }
            return handled;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            swipeArmed = false;
            swipeKey = 0;
            endSelectMode();
            return false;
        }
        return false;
    }

    /** 停下 native 的按键状态：补发一个 ACTION_CANCEL，避免它卡在按下/长按态。 */
    private static void cancelNative(XC_MethodHook.MethodHookParam param, MotionEvent ev) {
        try {
            MotionEvent cancel = MotionEvent.obtain(ev.getDownTime(), ev.getEventTime(),
                    MotionEvent.ACTION_CANCEL, ev.getX(), ev.getY(), 0);
            XposedBridge.invokeOriginalMethod(param.method, param.thisObject, new Object[]{cancel});
            cancel.recycle();
            HeLog.f("SWIPE", "已向 native 补发 ACTION_CANCEL");
        } catch (Throwable t) {
            HeLog.f("ERR", "补发 ACTION_CANCEL 失败: " + t);
        }
    }

    /**
     * 26 键的行几何：豆包把键区按 dp 常量排布（本机实测 1080×791、density=2.75 时
     * 首行顶 171px、行高 129px、行距 157px，即 62.2 / 46.9 / 57.1dp）。
     * 只要按键盘自身高度和密度换算，换任何分辨率/密度都自动成立；
     * 高度明显不是常规值时退化为按比例切分，保证不会画到键盘外。
     */
    private static float[] geomOf(View view) {
        float d = view.getResources().getDisplayMetrics().density;
        float h = view.getHeight();
        float top = 62.2f * d;
        float bottom = 7.3f * d;
        float gap = 10.2f * d;
        float rows = h - top - bottom - 3f * gap;
        if (rows <= 0f || rows > h) {
            top = 0.2162f * h;
            rows = 0.6521f * h;
            gap = 0.03546f * h;
        }
        float rowH = rows / 4f;
        return new float[]{top, rowH, rowH + gap};
    }

    /** 按豆包 26 键的真实网格换算键位（横向 10 等分，纵向按 dp 行几何）。 */
    private static char keyAt(Object viewObj, float x, float y) {
        if (!(viewObj instanceof View)) return 0;
        View view = (View) viewObj;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0) return 0;
        float unit = w / 10f;
        float[] g = geomOf(view);
        int row = (int) ((y - g[0]) / g[2]);
        if (y < g[0]) return 0;
        if (row < 0 || row > 2) return 0;
        float fx = x / unit;
        if (fx < 0f || fx >= 10f) return 0;
        if (row == 0) {
            int i = (int) fx;
            if (i > 9) i = 9;
            return ROW1.charAt(i);
        }
        if (row == 1) {
            int i = (int) (fx + 0.5f) - 1;
            if (i < 0) i = 0;
            if (i > 8) i = 8;
            return ROW2.charAt(i);
        }
        int i = (int) (fx - 1.5f);
        if (i < 0) i = 0;
        if (i > 6) i = 6;
        return ROW3.charAt(i);
    }

    /** 键位 -> 动作名（一期只做这六个，其余二期）。 */
    private static String actionForKey(char key) {
        switch (Character.toLowerCase(key)) {
            case 'z': return "selectall";
            case 'x': return "cut";
            case 'c': return "copy";
            case 'v': return "paste";
            case 'q': return "imepicker";
            case 'n': return "parastart";
            case 'm': return "paraend";
            case 'j': return "docstart";
            case 'k': return "docend";
            case 'h': return "moveselect";
            case 's': return "undo";
            case 'd': return "redo";
            default: return null;
        }
    }

    /** 键内标签，最多两个字。 */
    private static String labelForKey(char key) {
        switch (Character.toLowerCase(key)) {
            case 'z': return "全选";
            case 'x': return "剪切";
            case 'c': return "复制";
            case 'v': return "粘贴";
            case 'q': return "切换";
            case 'n': return "段前";
            case 'm': return "段后";
            case 'j': return "最前";
            case 'k': return "最后";
            case 'h': return "划选";
            case 's': return "撤销";
            case 'd': return "重做";
            default: return null;
        }
    }

    private static float density() {
        try {
            return android.content.res.Resources.getSystem().getDisplayMetrics().density;
        } catch (Throwable t) {
            return 3f;
        }
    }

    private static void performSwipeAction(char key) {
        String action = actionForKey(key);
        if (action == null) return;
        InputConnection ic = lastIc;
        if (ic == null) {
            HeLog.f("SWIPE", "键 " + key + " -> " + action + " 跳过：还没有 InputConnection");
            return;
        }
        long t0 = System.currentTimeMillis();
        boolean ok = false;
        try {
            ic.beginBatchEdit();
        } catch (Throwable ignored) {
        }
        try {
            ok = runSwipeAction(ic, action);
        } catch (Throwable t) {
            HeLog.f("ERR", "下滑动作 " + action + " 异常: " + t);
        } finally {
            try {
                ic.endBatchEdit();
            } catch (Throwable ignored) {
            }
        }
        HeLog.f("SWIPE", "键 " + key + " -> " + action + " ok=" + ok
                + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
    }

    private static boolean runSwipeAction(InputConnection ic, String action) {
        if ("selectall".equals(action)) return ic.performContextMenuAction(android.R.id.selectAll);
        if ("cut".equals(action)) return ic.performContextMenuAction(android.R.id.cut);
        if ("copy".equals(action)) return ic.performContextMenuAction(android.R.id.copy);
        if ("paste".equals(action)) return ic.performContextMenuAction(android.R.id.paste);
        if ("parastart".equals(action)) return moveToParagraph(ic, true);
        if ("paraend".equals(action)) return moveToParagraph(ic, false);
        if ("docstart".equals(action)) return ic.setSelection(0, 0);
        if ("docend".equals(action)) {
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            if (et == null || et.text == null) return false;
            int end = et.text.length();
            return ic.setSelection(end, end);
        }
        if ("movecursor".equals(action)) return enterMoveCursorMode();
        if ("undo".equals(action)) return performUndoRedo(ic, true);
        if ("redo".equals(action)) return performUndoRedo(ic, false);
        if ("imepicker".equals(action)) return showImePicker();
        return false;
    }

    /** 划移：进入豆包自己的「滑动移动光标」模式，之后在键盘上滑动即可挪光标。 */
    /** 切换输入法：从豆包 IME 服务拿 InputMethodManager，弹系统选择器。 */
    private static boolean showImePicker() {
        try {
            Class<?> cls = Class.forName(KEYBOARD_JNI, false, appLoader);
            Object jni = cls.getMethod("getKeyboardJni").invoke(null);
            if (jni == null) return false;
            Object service = cls.getMethod("getService").invoke(jni);
            if (!(service instanceof Context)) {
                HeLog.f("ERR", "取 IME 服务失败: " + service);
                return false;
            }
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            ((Context) service).getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) return false;
            imm.showInputMethodPicker();
            HeLog.f("SWIPE", "已弹出输入法选择器");
            return true;
        } catch (Throwable t) {
            HeLog.f("ERR", "切换输入法失败: " + t);
            return false;
        }
    }

    /** 撤销/重做：先走编辑器上下文菜单，不行再用 Ctrl+Z / Ctrl+Y 键事件。 */
    private static boolean performUndoRedo(InputConnection ic, boolean undo) {
        try {
            int id = undo ? android.R.id.undo : android.R.id.redo;
            if (ic.performContextMenuAction(id)) return true;
        } catch (Throwable ignored) {
        }
        try {
            long now = android.os.SystemClock.uptimeMillis();
            int code = undo ? android.view.KeyEvent.KEYCODE_Z : android.view.KeyEvent.KEYCODE_Y;
            if (!undo) code = android.view.KeyEvent.KEYCODE_Z;
            int mods = undo ? android.view.KeyEvent.META_CTRL_ON : (android.view.KeyEvent.META_CTRL_ON | android.view.KeyEvent.META_SHIFT_ON);
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, mods);
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, mods);
            ic.sendKeyEvent(down);
            ic.sendKeyEvent(up);
            return true;
        } catch (Throwable t) {
            HeLog.f("ERR", "撤销/重做键事件失败: " + t);
            return false;
        }
    }

    /** 剪贴板面板：豆包原生 showClipboardQuickInput(String)。 */
    private static boolean openClipboardPanel() {
        try {
            Class<?> cls = Class.forName(KEYBOARD_JNI, false, appLoader);
            Object jni = cls.getMethod("getKeyboardJni").invoke(null);
            if (jni == null) return false;
            cls.getMethod("showClipboardQuickInput", String.class).invoke(jni, "swipe");
            return true;
        } catch (Throwable t) {
            HeLog.f("ERR", "打开剪贴板失败: " + t);
            return false;
        }
    }

    /** 常用语面板：1.5.7 没暴露公开入口，按候选方法名逐个尝试。 */
    private static boolean openCommonPhrasePanel() {
        String[] names = {"showCommonPhrase", "openCommonPhrase", "showCommonPhraseView",
                "openCommonPhraseView", "showCommonPhrasePanel", "showQuickInput"};
        try {
            Class<?> cls = Class.forName(KEYBOARD_JNI, false, appLoader);
            Object jni = cls.getMethod("getKeyboardJni").invoke(null);
            if (jni == null) return false;
            for (String name : names) {
                try {
                    cls.getMethod(name).invoke(jni);
                    HeLog.f("SWIPE", "常用语入口命中: " + name);
                    return true;
                } catch (NoSuchMethodException ignored) {
                }
            }
            HeLog.f("ERR", "常用语没有可用入口");
            return false;
        } catch (Throwable t) {
            HeLog.f("ERR", "打开常用语失败: " + t);
            return false;
        }
    }

    // ---- 划选：原生移动光标 + 按锚点扩展选区 ----
    private static boolean selectMode;
    private static int selectAnchor = -1;
    private static int selectAppliedStart = -1;
    private static int selectAppliedEnd = -1;
    private static boolean selectApplying;
    private static int selectLogs;
    private static int selectTextLen;
    private static float selectStartX;

    private static void startSelectMode(float downX) {
        InputConnection ic = freshIc();
        selectMode = false;
        selectAnchor = -1;
        selectTextLen = 0;
        selectLogs = 0;
        selectStartX = downX;
        if (ic == null) return;
        try {
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            if (et != null && et.selectionStart >= 0) {
                selectAnchor = et.selectionStart;
                selectAppliedStart = selectAnchor;
                selectAppliedEnd = et.selectionEnd >= 0 ? et.selectionEnd : selectAnchor;
                selectTextLen = et.text != null ? et.text.length() : 0;
                selectMode = true;
            }
        } catch (Throwable t) {
            HeLog.f("ERR", "划选取锚点失败: " + t);
        }
        if (selectMode) {
            HeLog.f("SWIPE", "划选开始 anchor=" + selectAnchor + " len=" + selectTextLen);
        }
    }

    /** 横向位移换算成字符步进，直接把选区从锚点拉到位。 */
    private static void applySelectByDx(float x) {
        if (!selectMode || selectAnchor < 0 || selectApplying) return;
        float stepPx = 10f * density();
        int steps = (int) ((x - selectStartX) / stepPx);
        int pos = selectAnchor + steps;
        if (selectTextLen > 0) pos = Math.max(0, Math.min(selectTextLen, pos));
        int s = Math.min(selectAnchor, pos);
        int e = Math.max(selectAnchor, pos);
        if (s == selectAppliedStart && e == selectAppliedEnd) return;
        selectApplying = true;
        try {
            InputConnection ic = freshIc();
            if (ic != null) {
                boolean ok = ic.setSelection(s, e);
                selectAppliedStart = s;
                selectAppliedEnd = e;
                if (selectLogs < 10) {
                    selectLogs++;
                    HeLog.f("SWIPE", "选区 " + s + ".." + e + " steps=" + steps + " ok=" + ok);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            selectApplying = false;
        }
    }

    private static void endSelectMode() {
        if (!selectMode) return;
        selectMode = false;
        selectAnchor = -1;
        HeLog.f("SWIPE", "划选结束");
    }

    /** native 每次挪动光标都会回调这里，我们把选区从锚点拉到新光标位置。 */
    private static void extendSelection(int newStart) {
        if (!selectMode || selectApplying || selectAnchor < 0) return;
        int s = Math.min(selectAnchor, newStart);
        int e = Math.max(selectAnchor, newStart);
        if (s == selectAppliedStart && e == selectAppliedEnd) return;
        selectApplying = true;
        try {
            InputConnection ic = freshIc();
            if (ic == null) return;
            boolean ok = ic.setSelection(s, e);
            selectAppliedStart = s;
            selectAppliedEnd = e;
            if (selectLogs < 12) {
                selectLogs++;
                HeLog.f("SWIPE", "选区 " + s + ".." + e + " ok=" + ok + " 来自 " + newStart);
            }
        } catch (Throwable ignored) {
        } finally {
            selectApplying = false;
        }
    }

    /** 取当前真正生效的输入连接，避免用到旧输入框的缓存连接。 */
    private static InputConnection freshIc() {
        try {
            Class<?> cls = Class.forName(KEYBOARD_JNI, false, appLoader);
            Object jni = cls.getMethod("getKeyboardJni").invoke(null);
            Object svc = jni.getClass().getMethod("getService").invoke(jni);
            if (svc instanceof android.inputmethodservice.InputMethodService) {
                InputConnection c = ((android.inputmethodservice.InputMethodService) svc).getCurrentInputConnection();
                if (c != null) return c;
            }
        } catch (Throwable ignored) {
        }
        return lastIc;
    }

    private static boolean enterMoveCursorMode() {        try {
            Class<?> cls = Class.forName(KEYBOARD_JNI, false, appLoader);
            Object jni = cls.getMethod("getKeyboardJni").invoke(null);
            if (jni == null) return false;
            cls.getMethod("enterMoveCursorMode").invoke(jni);
            HeLog.f("SWIPE", "已进入滑动移动光标模式");
            return true;
        } catch (Throwable t) {
            HeLog.f("ERR", "进入移动光标模式失败: " + t);
            return false;
        }
    }

    /** 光标挪到本段段首/段尾（以换行为段界，文本开头/结尾视为段界）。 */
    private static boolean moveToParagraph(InputConnection ic, boolean start) {
        ExtractedText et;
        try {
            et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        } catch (Throwable t) {
            return false;
        }
        if (et == null || et.text == null) return false;
        CharSequence text = et.text;
        int cursor = et.selectionStart;
        if (cursor < 0 || cursor > text.length()) return false;
        int target;
        if (start) {
            int nl = -1;
            for (int i = cursor - 1; i >= 0; i--) {
                if (text.charAt(i) == '\n') {
                    nl = i;
                    break;
                }
            }
            target = nl < 0 ? 0 : nl + 1;
        } else {
            int nl = -1;
            for (int i = cursor; i < text.length(); i++) {
                if (text.charAt(i) == '\n') {
                    nl = i;
                    break;
                }
            }
            target = nl < 0 ? text.length() : nl;
        }
        return ic.setSelection(target, target);
    }

    private static String procName() {
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/self/cmdline"));
            String s = br.readLine();
            br.close();
            return s == null ? "?" : s.replace('\u0000', ' ').trim();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 对候选类挂触摸/绘制探针，只记前几条，用来找真正的键盘宿主。 */
    private static void hookProbe(ClassLoader loader, String cls) {
        try {
            Class<?> c = Class.forName(cls, false, loader);
            final String shortName = c.getSimpleName();
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (probeHost >= 20) return;
                        Object a = param.args.length > 0 ? param.args[0] : null;
                        String extra = "";
                        if (a instanceof MotionEvent) {
                            MotionEvent ev = (MotionEvent) a;
                            if (ev.getActionMasked() != MotionEvent.ACTION_DOWN) return;
                            extra = " act=DOWN x=" + (int) ev.getX() + " y=" + (int) ev.getY();
                        }
                        probeHost++;
                        HeLog.f("HOST", shortName + "." + param.method.getName()
                                + " size=" + ((View) param.thisObject).getWidth() + "x"
                                + ((View) param.thisObject).getHeight() + extra
                                + " children=" + (((View) param.thisObject) instanceof ViewGroup
                                ? ((ViewGroup) param.thisObject).getChildCount() : -1));
                    } catch (Throwable ignore) {
                    }
                }
            };
            int n = 0;
            for (String m : new String[]{"onTouchEvent", "dispatchTouchEvent", "onDraw", "onLayout"}) {
                java.util.Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(c, m, h);
                n += s == null ? 0 : s.size();
            }
            HeLog.f("INIT", "探针 " + shortName + " 挂钩数=" + n);
        } catch (Throwable t) {
            HeLog.f("INIT", "探针 " + cls + " 失败: " + t);
        }
    }

    /** 抓 IME 服务本体，再从它的窗口拿到真正的 decor 视图树。 */
    private static void hookImeAnchor(ClassLoader loader) {
        try {
            Class<?> c = Class.forName("com.bytedance.android.doubaoime.KeyboardJni", false, loader);
            XposedBridge.hookAllMethods(c, "getService", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.getResult() != null) imeService = param.getResult();
                }
            });
            XposedBridge.hookAllMethods(c, "startInputView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        dumpImeWindow(param.thisObject);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "取 IME 窗口失败(startInputView): " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(c, "onWindowShown", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        dumpImeWindow(param.thisObject);
                    } catch (Throwable t) {
                        HeLog.f("ERR", "取 IME 窗口失败(onWindowShown): " + t);
                    }
                }
            });
            HeLog.f("INIT", "IME 锚点已挂");
        } catch (Throwable t) {
            HeLog.f("ERR", "IME 锚点失败: " + t);
        }
    }

    private static void dumpImeWindow(Object jni) throws Exception {
        if (imeService == null && jni != null) {
            Class<?> c = jni.getClass();
            while (c != null && imeService == null) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!f.getName().equals("mImeService")) continue;
                    f.setAccessible(true);
                    imeService = f.get(java.lang.reflect.Modifier.isStatic(f.getModifiers()) ? null : jni);
                    break;
                }
                c = c.getSuperclass();
            }
        }
        if (imeService == null) {
            HeLog.f("ERR", "imeService 为空");
            return;
        }
        Object softWindow = imeService.getClass().getMethod("getWindow").invoke(imeService);
        Object dialog = softWindow.getClass().getMethod("getWindow").invoke(softWindow);
        View decor = ((android.view.Window) dialog).getDecorView();
        HeLog.f("VIEW", "DECOR " + decor.getClass().getName() + " "
                + decor.getWidth() + "x" + decor.getHeight()
                + " children=" + ((ViewGroup) decor).getChildCount());
        dumpHier(decor, 0, 0, "decor");
    }

    /** 只导一次视图树，看按键到底是不是子 View、有没有 keycode 字段。 */
    private static void dumpHierarchyOnce(View root) {        if (hierDumped) return;
        hierDumped = true;
        hierLines = 0;
        try {
            dumpHier(root, 0, 0, "root");
        } catch (Throwable t) {
            HeLog.f("ERR", "导出视图树失败: " + t);
        }
    }

    private static void dumpHier(View v, int depth, int idx, String path) {
        if (depth > 3 || hierLines > 120) return;
        hierLines++;
        StringBuilder sb = new StringBuilder("VIEW ");
        sb.append(path).append(" d").append(depth).append(' ');
        sb.append(v.getClass().getSimpleName());
        sb.append('[').append(v.getLeft()).append(',').append(v.getTop()).append(',')
                .append(v.getRight()).append(',').append(v.getBottom()).append(']');
        sb.append(" ").append(v.getWidth()).append('x').append(v.getHeight());
        if (v.getTag() != null) sb.append(" tag=").append(v.getTag());
        sb.append(keyFields(v));
        HeLog.f("VIEW", sb.toString());
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                dumpHier(g.getChildAt(i), depth + 1, i, path + "/" + i + ":" + g.getChildAt(i).getClass().getSimpleName());
            }
        }
    }

    private static String keyFields(Object o) {
        if (!(o instanceof View)) return "";
        StringBuilder sb = new StringBuilder();
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                String n = f.getName().toLowerCase();
                if (!n.contains("keycode") && !n.contains("char") && !n.contains("text")
                        && !n.contains("width_weight")) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(o);
                    if (val == null) continue;
                    sb.append(' ').append(f.getName()).append('=');
                    if (val instanceof char[]) sb.append(new String((char[]) val));
                    else if (!(val instanceof android.graphics.Bitmap)) sb.append(val);
                } catch (Throwable ignore) {
                }
            }
            c = c.getSuperclass();
        }
        return sb.toString();
    }

    /** 探测：记录原生把每个字母画在哪个坐标。 */
    private static void probeDrawText(String text, Object[] args) {        char c = text.charAt(0);
        Integer seen = probeCounts.get(c);
        int n = seen == null ? 0 : seen;
        if (n >= 3) return;
        probeCounts.put(c, n + 1);
        StringBuilder sb = new StringBuilder("DT ").append(c);
        for (int i = 1; i < args.length; i++) {
            Object a = args[i];
            sb.append(' ').append(i).append('=');
            if (a == null) {
                sb.append("null");
            } else if (a instanceof Float) {
                sb.append((int) ((Float) a).floatValue());
            } else if (a instanceof Number || a instanceof Boolean) {
                sb.append(a);
            } else {
                sb.append(a.getClass().getSimpleName());
            }
        }
        HeLog.f("PROBE", sb.toString());
    }

    /** 延迟挂标签层，避免在 onDraw 里直接改视图树。 */
    private static final class LabelAttachTask implements Runnable {
        private final View host;

        LabelAttachTask(View host) {
            this.host = host;
        }

        @Override
        public void run() {
            attachSwipeLabels(host);
        }
    }

    /** 在键盘上叠一层只读标签层，在对应键的字母下方画 2 字功能名。 */
    private static void attachSwipeLabels(View host) {
        if (!(host instanceof ViewGroup)) return;
        try {
            ViewGroup vg = (ViewGroup) host;
            SwipeLabelView existing = labelOverlays.get(host);
            if (existing != null) {
                existing.invalidate();
                return;
            }
            SwipeLabelView overlay = new SwipeLabelView(host.getContext());
            overlay.setClickable(false);
            overlay.setFocusable(false);
            vg.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            labelOverlays.put(host, overlay);
            HeLog.f("SWIPE", "键内功能标签层已挂上");
        } catch (Throwable t) {
            HeLog.f("ERR", "挂标签层失败: " + t);
        }
    }

    private static final class SwipeLabelView extends View {
        private final android.graphics.Paint textPaint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final float density;

        SwipeLabelView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            textPaint.setColor(0xC93A3D42);
            textPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
            textPaint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            View host = (View) getParent();
            if (host == null) return;
            float unit = host.getWidth() / 10f;
            float[] g = geomOf(host);
            float top = g[0];
            float rowH = g[1];
            float pitch = g[2];
            textPaint.setTextSize(Math.min(9.4f * density, 0.38f * unit));
            float baselineOff = rowH - 2.6f * density;
            for (int row = 0; row < 3; row++) {
                String keys = row == 0 ? ROW1 : (row == 1 ? ROW2 : ROW3);
                float firstCenter = row == 0 ? 0.5f * unit : (row == 1 ? unit : 2f * unit);
                float y = top + row * pitch + baselineOff;
                for (int i = 0; i < keys.length(); i++) {
                    drawLabel(canvas, keys.charAt(i), firstCenter + i * unit, y);
                }
            }
        }

        private void drawLabel(Canvas canvas, char key, float cx, float cy) {
            String label = labelForKey(key);
            if (label == null) return;
            canvas.drawText(label, cx, cy, textPaint);
        }
    }

    // =====================================================================
    // 工具
    // =====================================================================

    private static boolean containsHan(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3400 && c <= 0x4DBF) || (c >= 0x4E00 && c <= 0x9FFF)) return true;
        }
        return false;
    }

    private static String firstLine(String path) {
        try {
            File file = new File(path);
            if (!file.isFile()) return null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String value = reader.readLine();
                return value == null ? null : value.trim();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<String> readAllLines(String path) {
        List<String> lines = new ArrayList<>();
        try {
            File file = new File(path);
            if (!file.isFile()) return lines;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    lines.add(line);
                }
            }
        } catch (Throwable ignored) {
        }
        return lines;
    }
}
