package com.example.panesunlock;

import android.content.Context;
import android.provider.Settings;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

/**
 * 多应用解锁模块入口（LSPosed 通过 assets/xposed_init 找到本类）。
 *
 * 机制：
 *  1) 读取 assets/hooks.json（失败回退 DEFAULT_JSON），按包名匹配目标应用；
 *  2) 格窗（io.github.yishisanren.panes）走 bundle_forge：强制 android.os.BaseBundle
 *     的 LICENSE_UNLOCKED / LICENSE_TRIAL 读取（覆盖 App 与 SystemUI 宿主），并注入永久试用令牌；
 *  3) 其它应用按 JSON 里的 rules 做 simplehook 式“改返回值”等通用 hook。
 *
 * 新增/修改应用只改 hooks.json，无需改代码（重编即可）。
 */
public class MultiAppHookModule implements IXposedHookLoadPackage {

    private static final String PANES = "io.github.yishisanren.panes";
    private static final String SYSTEMUI = "com.android.systemui";
    /** 本模块自身包名；方案 B 用于在格窗进程里隐藏它，绕过篡改检测。 */
    private static final String MODULE_PKG = "com.example.panesunlock";

    /**
     * 格窗宿主里真正的授权闸门：混淆类 wg（默认包），run 在 SystemUI 进程。
     * 设置页显示的“已解锁”只读 Bundle，而功能是否可用全部走 wg.a()（见
     * NeXtepWindowController.paidAllowed / pauseTrialAllows / turnsLandscape）。
     * 这就是“显示已解锁、功能没效果”的根因。
     */
    private static final String PANES_LICENSE_CLASS = "wg";
    /** 各版本的授权状态类混淆名（R8 每版不同）：3.4.9 / 3.5.0 / 3.5.6。 */
    private static final String[] LICENSE_STATE_CLASSES = {
            "Leerwybvpn", "kjfohwiof", "uumfko"
    };
    private static final String PANES_CONTROLLER_CLASS =
            "io.github.lujinxin.nextep.systemui.NeXtepWindowController";
    private static final String PANES_TOOLS_CLASS =
            "io.github.lujinxin.nextep.systemui.WorkbenchToolsController";
    /** App 侧场景编辑卡：scenesAllowed() 为 false 时保存≥2场景会弹“格窗试用已结束”对话框。 */
    private static final String PANES_SETTINGS_CARD_CLASS =
            "io.github.lujinxin.nextep.config.WorkbenchSettingsCard";
    /** 已经挂过的类：格窗会用自己的 ClassLoader 多次加载同一份 dex，必须逐个副本都挂。 */
    private static final java.util.Set<Class<?>> LICENSE_HOOKED =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Class<?>, Boolean>());
    private static volatile boolean licenseWatcherInstalled = false;

    private static final String K_UNLOCKED = "io.github.yishisanren.panes.extra.LICENSE_UNLOCKED";
    private static final String K_TRIAL = "io.github.yishisanren.panes.extra.LICENSE_TRIAL";
    private static final String K_MACHINE = "io.github.yishisanren.panes.extra.LICENSE_MACHINE";
    /** 4.0 新增：功能位掩码（int），SystemUiLicense.eeoiwauty 用它按位判断单个功能是否放行。 */
    private static final String K_ALLOWED = "io.github.yishisanren.panes.extra.LICENSE_ALLOWED";
    /** 4.0 新增：是否走服务端回执；置 true 可跳过“回执伪造”判定。 */
    private static final String K_BACKED = "io.github.yishisanren.panes.extra.LICENSE_BACKED";
    private static final long TRIAL_FOREVER = 4102444800000L; // 2100-01-01

    /** 已加载类名→Class 缓存：R8 每版改名，靠它从调用栈“按名字”找回授权类。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Class<?>> CLASS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Class<?>>();
    private static volatile ClassLoader LP_CLASS_LOADER;
    private static volatile boolean LICENSE_DISCOVERED = false;
    /** 记录见过的 ClassLoader：授权类可能在其加载器里，发现时逐个尝试 findClass。 */
    private static final java.util.Set<ClassLoader> SEEN_LOADERS =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<ClassLoader, Boolean>());

    private static List<HookConf.AppEntry> CONFIG;
    private static XSharedPreferences XPREFS;
    private static String LOADED_USER_JSON;
    private static Map<String, List<UserHookStore.HookEntry>> USER_RULES;
    private static Map<String, UserHookStore.AppEntry> USER_APPS;

    static {
        String json = readAssets();
        CONFIG = HookConf.parse(json != null ? json : HookConf.DEFAULT_JSON);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (CONFIG == null) return;
        String pkg = lpparam.packageName;

        // 格窗主机制：覆盖 App、SystemUI 以及 system_server
        // 格窗的窗口/场景控制（置顶播放、slot 交换、多场景）在 system 进程里执行，必须一并放行
        String proc = lpparam.processName;
        boolean panesHost = PANES.equals(pkg) || SYSTEMUI.equals(pkg)
                || "android".equals(pkg) || "system".equals(pkg)
                || "android".equals(proc) || "system".equals(proc);
        if (panesHost) {
            try {
                Class<?> baseBundle = XposedHelpers.findClass("android.os.BaseBundle", lpparam.classLoader);
                hookBundle(baseBundle);
            } catch (Throwable ignored) {
                // 框架类必然存在
            }
            // Bundle 可能自己重写了这些 getter，单独再 hook 一次，确保 LICENSE_* 强制生效
            try {
                Class<?> bundle = XposedHelpers.findClass("android.os.Bundle", lpparam.classLoader);
                hookBundle(bundle);
            } catch (Throwable ignored) {
            }
            // 真正放行功能：格窗授权校验（App / SystemUI / system_server）
            hookPanesLicense(lpparam);
            // 抗混淆兜底：直接拦截"格窗试用已结束"弹框（不依赖类名）
            installDialogSuppressor();
            installToastSuppressor();
            // 3.5.8：补全"签名证据"集合，绕开"安装包不是官方版本"判定
            installCrackEvidencePatch();
            // 方案 B：隐藏本模块包，使格窗的模块检测枚举不到
            // 仅在格窗 App / SystemUI 做，避免影响 system_server 的包管理
            if (PANES.equals(pkg) || SYSTEMUI.equals(pkg)) {
                hookHideModulePackage(lpparam);
            }
        }

        // 通用应用规则（可在模块 App 里按包名开关）
        for (HookConf.AppEntry app : CONFIG) {
            if (app.pkg.equals(pkg)) {
                if (PANES.equals(pkg)) injectTrialToken();
                if (builtinEnabled(pkg)) {
                    for (HookConf.Rule r : app.rules) {
                        if (!"bundle_forge".equals(r.type)) {
                            applyRule(r, lpparam);
                        }
                    }
                }
                break;
            }
        }

        // 用户自定义 hook（拓展页配置，SimpleHook 式）
        List<UserHookStore.HookEntry> userRules = userRulesFor(pkg);
        UserHookStore.AppEntry appSettings = USER_APPS == null ? null : USER_APPS.get(pkg);
        if (appSettings == null && (userRules == null || userRules.isEmpty())) return;

        XposedBridge.log("[PanesUnlock] " + pkg + " 已注入，应用 "
                + (userRules == null ? 0 : userRules.size()) + " 条拓展 hook");
        if (appSettings != null) applyAppToggles(appSettings, lpparam);
        if (userRules != null) {
            for (UserHookStore.HookEntry h : userRules) {
                applyUserRule(h, lpparam);
            }
        }
    }

    // ---------------- 用户自定义 hook（拓展） ----------------

    private static XSharedPreferences xPrefs() {
        if (XPREFS == null) {
            try {
                XPREFS = new XSharedPreferences("com.example.panesunlock", UserHookStore.PREFS);
                XPREFS.makeWorldReadable();
            } catch (Throwable t) {
                return null;
            }
        }
        try {
            XPREFS.reload();
        } catch (Throwable ignored) {
        }
        return XPREFS;
    }

    private static boolean builtinEnabled(String pkg) {
        XSharedPreferences p = xPrefs();
        return p == null || p.getBoolean("enabled_" + pkg, true);
    }

    private static List<UserHookStore.HookEntry> userRulesFor(String pkg) {
        try {
            XSharedPreferences p = xPrefs();
            if (p == null) {
                XposedBridge.log("[PanesUnlock] 无法读取模块配置（XSharedPreferences 不可用）");
                return null;
            }
            String json = p.getString(UserHookStore.KEY_CONFIG, null);
            if (json == null || json.trim().isEmpty()) return null;
            if (USER_RULES == null || !json.equals(LOADED_USER_JSON)) {
                LOADED_USER_JSON = json;
                List<UserHookStore.AppEntry> apps = UserHookStore.parseConfig(json);
                USER_RULES = UserHookStore.toMap(apps);
                USER_APPS = UserHookStore.toAppMap(apps);
                XposedBridge.log("[PanesUnlock] 配置已加载，共 " + USER_APPS.size() + " 个启用应用");
            }
            List<UserHookStore.HookEntry> rules = USER_RULES.get(pkg);
            if (rules == null) {
                XposedBridge.log("[PanesUnlock] 当前进程 " + pkg + " 不在拓展配置中；已配置: " + USER_RULES.keySet());
            }
            return rules;
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 读取拓展配置异常: " + t);
            return null;
        }
    }

    /** 待类可用后再挂的规则（加固 / 动态 dex 场景下 handleLoadPackage 时类还不存在） */
    private static class PendingRule {
        final UserHookStore.HookEntry h;
        final XC_LoadPackage.LoadPackageParam lp;

        PendingRule(UserHookStore.HookEntry h, XC_LoadPackage.LoadPackageParam lp) {
            this.h = h;
            this.lp = lp;
        }
    }

    private static final List<PendingRule> PENDING_RULES = new ArrayList<>();
    private static boolean classLoaderHooked = false;

    private void applyUserRule(UserHookStore.HookEntry h, XC_LoadPackage.LoadPackageParam lp) {
        if (h == null || h.className == null || h.className.isEmpty()) return;
        if (h.useAttach) {
            hookWhenAttached(h, lp);
            return;
        }
        try {
            Class<?> clazz = XposedHelpers.findClass(h.className, lp.classLoader);
            applyUserRuleToClass(clazz, h, lp);
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 类暂不可用，等待加载: " + h.className);
            hookWhenClassLoaded(h, lp);
        }
    }

    /** ClassLoader 开关：等 Application.attach(BackContext) 后用其 ClassLoader 挂 Hook */
    private static final List<PendingRule> ATTACH_RULES = new ArrayList<>();
    private static boolean attachHooked = false;

    private void hookWhenAttached(UserHookStore.HookEntry h, XC_LoadPackage.LoadPackageParam lp) {
        synchronized (ATTACH_RULES) {
            ATTACH_RULES.add(new PendingRule(h, lp));
            if (attachHooked) return;
            attachHooked = true;
        }
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("android.app.Application", lp.classLoader),
                    "onCreate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (!(p.thisObject instanceof Context)) return;
                            ClassLoader cl = ((Context) p.thisObject).getClassLoader();
                            List<PendingRule> todo;
                            synchronized (ATTACH_RULES) {
                                todo = new ArrayList<>(ATTACH_RULES);
                                ATTACH_RULES.clear();
                            }
                            for (PendingRule pr : todo) {
                                try {
                                    Class<?> clazz = XposedHelpers.findClass(pr.h.className, cl);
                                    XposedBridge.log("[PanesUnlock] attach 后 ClassLoader 命中: "
                                            + pr.h.className);
                                    applyUserRuleToClass(clazz, pr.h, pr.lp);
                                } catch (Throwable t) {
                                    hookWhenClassLoaded(pr.h, pr.lp);
                                }
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 注册 attach Hook 失败: " + t);
        }
    }

    /** 监听 ClassLoader.loadClass，目标类真正被加载时补挂 hook */
    private void hookWhenClassLoaded(UserHookStore.HookEntry h, XC_LoadPackage.LoadPackageParam lp) {
        synchronized (PENDING_RULES) {
            PENDING_RULES.add(new PendingRule(h, lp));
            if (classLoaderHooked) return;
            classLoaderHooked = true;
        }
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (!(r instanceof Class)) return;
                    String name = ((Class<?>) r).getName();
                    List<PendingRule> matched = new ArrayList<>();
                    synchronized (PENDING_RULES) {
                        java.util.Iterator<PendingRule> it = PENDING_RULES.iterator();
                        while (it.hasNext()) {
                            PendingRule pr = it.next();
                            if (name.equals(pr.h.className)) {
                                matched.add(pr);
                                it.remove();
                            }
                        }
                    }
                    for (PendingRule pr : matched) {
                        try {
                            XposedBridge.log("[PanesUnlock] 延迟命中类加载: " + name);
                            applyUserRuleToClass((Class<?>) r, pr.h, pr.lp);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 注册延迟 hook 失败: " + t);
        }
    }

    private void applyUserRuleToClass(Class<?> clazz, UserHookStore.HookEntry h,
                                      XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (UserHookStore.MODE_STATIC.equals(h.mode)) {
                applyStaticField(clazz, h);
                XposedBridge.log("[PanesUnlock] 已 hook 静态变量 " + h.className + "." + h.fieldName);
                return;
            }

            XC_MethodHook hook = makeUserHook(h, lp.packageName);
            Class<?>[] pts = parseParamTypes(h.paramTypes, lp.classLoader);
            if (UserHookStore.MODE_PARAMS.equals(h.mode) && pts == null) {
                return; // 参数替换必须能确定参数类型
            }

            String mn = h.methodName == null ? "" : h.methodName.trim();
            if (mn.isEmpty()) mn = "*"; // 记录类/静态变量等允许不填方法名 → hook 全部方法

            if ("<init>".equals(mn)) {
                if (pts != null) {
                    Object[] args = new Object[pts.length + 1];
                    System.arraycopy(pts, 0, args, 0, pts.length);
                    args[pts.length] = hook;
                    XposedHelpers.findAndHookConstructor(clazz, args);
                } else {
                    XposedBridge.hookAllConstructors(clazz, hook);
                }
                XposedBridge.log("[PanesUnlock] 已 hook 构造 " + h.className);
                return;
            }

            if ("*".equals(mn)) {
                for (Method m : clazz.getDeclaredMethods()) {
                    XposedBridge.hookMethod(m, hook);
                }
                XposedBridge.log("[PanesUnlock] 已 hook 全部方法 " + h.className);
                return;
            }
            if (pts == null) {
                java.util.Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(clazz, mn, hook);
                XposedBridge.log("[PanesUnlock] 已 hook " + h.className + "." + mn
                        + "，匹配 " + (hooks == null ? 0 : hooks.size()) + " 个重载");
            } else {
                Object[] args = new Object[pts.length + 1];
                System.arraycopy(pts, 0, args, 0, pts.length);
                args[pts.length] = hook;
                XposedHelpers.findAndHookMethod(clazz, mn, args);
                XposedBridge.log("[PanesUnlock] 已 hook " + h.className + "." + mn + "（精确签名）");
            }
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] hook 失败 " + h.className + "."
                    + h.methodName + " (" + h.mode + "): " + t);
        }
    }

    private void applyStaticField(Class<?> clazz, UserHookStore.HookEntry h) {
        try {
            if (h.fieldName == null || h.fieldName.isEmpty()) return;
            Field f = XposedHelpers.findField(clazz, h.fieldName);
            f.setAccessible(true);
            Object v = UserHookStore.coerce(UserHookStore.parseValue(h.value), f.getType());
            f.set(null, v);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 应用级开关（「配置：xxx」页） ----------------

    /** 应用级检测/网络开关，尽力而为，单项失败不影响其它项 */
    private void applyAppToggles(final UserHookStore.AppEntry a,
                                 XC_LoadPackage.LoadPackageParam lp) {
        if (a.toast) toastInTarget(a.label);
        if (a.blockAccessibility) {
            hookSettingsInt("android.provider.Settings$Secure", lp,
                    "accessibility_enabled", 0);
            hookSettingsString("android.provider.Settings$Secure", lp,
                    "enabled_accessibility_services", "");
            try {
                Class<?> am = XposedHelpers.findClass(
                        "android.view.accessibility.AccessibilityManager", lp.classLoader);
                XposedBridge.hookAllMethods(am, "getEnabledAccessibilityServiceList",
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                p.setResult(new java.util.ArrayList<>());
                            }
                        });
            } catch (Throwable ignored) {
            }
        }
        if (a.blockDevOptions) {
            hookSettingsInt("android.provider.Settings$Global", lp,
                    "development_settings_enabled", 0);
        }
        if (a.blockUsbDebug) {
            hookSettingsInt("android.provider.Settings$Global", lp, "adb_enabled", 0);
        }
        if (a.blockVm || a.blockEnv) {
            hookSettingsInt("android.provider.Settings$Global", lp, "adb_enabled", 0);
            try {
                XposedHelpers.findAndHookMethod("android.os.SystemProperties", lp.classLoader,
                        "get", String.class, new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                Object k = p.args.length > 0 ? p.args[0] : null;
                                if (k instanceof String && suspicious((String) k)) p.setResult("");
                            }
                        });
            } catch (Throwable ignored) {
            }
            // 仅对明确的 Root / Xposed 特征路径返回 false，避免误伤普通文件路径
            try {
                XposedHelpers.findAndHookMethod("java.io.File", lp.classLoader, "exists",
                        new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                try {
                                    String path = ((java.io.File) p.thisObject)
                                            .getAbsolutePath().toLowerCase();
                                    for (String marker : ROOT_MARKERS) {
                                        if (path.contains(marker)) {
                                            p.setResult(false);
                                            return;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } catch (Throwable ignored) {
            }
        }
        if (a.hideVpn && !a.hideProxy) {
            try {
                Class<?> nc = XposedHelpers.findClass(
                        "android.net.NetworkCapabilities", lp.classLoader);
                XposedBridge.hookAllMethods(nc, "hasTransport", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        // NetworkCapabilities.TRANSPORT_VPN = 4
                        if (p.args.length > 0 && p.args[0] instanceof Integer
                                && (Integer) p.args[0] == 4) {
                            p.setResult(false);
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }
    }

    private static final String[] ROOT_MARKERS = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/magisk/", "magiskhide", "/data/adb/magisk",
            "xposedbridge", "lsposed", "riru", "zygisk"
    };

    private static boolean suspicious(String key) {
        String k = key.toLowerCase();
        return k.contains("xposed") || k.contains("magisk") || k.contains("riru")
                || k.contains("debug") || k.contains("emulator") || k.contains("goldfish");
    }

    private void hookSettingsInt(String cls, XC_LoadPackage.LoadPackageParam lp,
                                 final String key, final int value) {
        try {
            Class<?> c = XposedHelpers.findClass(cls, lp.classLoader);
            XposedBridge.hookAllMethods(c, "getInt", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args.length > 1 && p.args[1] instanceof String
                            && key.equals(p.args[1])) {
                        p.setResult(value);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void hookSettingsString(String cls, XC_LoadPackage.LoadPackageParam lp,
                                    final String key, final String value) {
        try {
            Class<?> c = XposedHelpers.findClass(cls, lp.classLoader);
            XposedBridge.hookAllMethods(c, "getString", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args.length > 1 && p.args[1] instanceof String
                            && key.equals(p.args[1])) {
                        p.setResult(value);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void toastInTarget(final String label) {
        try {
            final Context ctx = currentApplication();
            if (ctx == null) return;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    android.widget.Toast.makeText(ctx, "Panes Unlock 已生效：" + label,
                            android.widget.Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private XC_MethodHook makeUserHook(final UserHookStore.HookEntry h, final String pkg) {
        return new XC_MethodHook() {
            private String tag() {
                return "[PanesUnlock][" + pkg + "] " + h.className + "."
                        + (h.methodName == null || h.methodName.isEmpty() ? "*" : h.methodName);
            }

            private Class<?> returnType(MethodHookParam p) {
                if (h.returnType != null && !h.returnType.trim().isEmpty()) {
                    String t = h.returnType.trim();
                    Class<?> c = primitiveFor(t);
                    if (c != null) return c;
                    try {
                        return XposedHelpers.findClass(t,
                                ((Member) p.method).getDeclaringClass().getClassLoader());
                    } catch (Throwable ignored) {
                    }
                }
                return (p.method instanceof Method)
                        ? ((Method) p.method).getReturnType()
                        : (p.method instanceof Constructor ? void.class : Object.class);
            }

            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Class<?> rt = returnType(p);
                    String m = h.mode;
                    if (UserHookStore.MODE_RETURN.equals(m)) {
                        p.setResult(UserHookStore.coerce(UserHookStore.parseValue(h.value), rt));
                    } else if (UserHookStore.MODE_INTERCEPT.equals(m)) {
                        p.setResult(UserHookStore.defaultValueFor(rt));
                    } else if (UserHookStore.MODE_PARAMS.equals(m)) {
                        String[] vals = h.value.split(",", -1);
                        for (int i = 0; i < vals.length && i < p.args.length; i++) {
                            String s = vals[i].trim();
                            if (s.isEmpty()) continue;
                            Object parsed = UserHookStore.parseValue(s);
                            p.args[i] = (p.args[i] != null)
                                    ? UserHookStore.coerce(parsed, p.args[i].getClass())
                                    : parsed;
                        }
                    } else if (UserHookStore.MODE_LOG_PARAMS.equals(m) || UserHookStore.MODE_LOG_BOTH.equals(m)) {
                        StringBuilder sb = new StringBuilder(tag() + " 参数: ");
                        for (int i = 0; i < p.args.length; i++) {
                            sb.append("arg").append(i).append("=").append(p.args[i]).append(" ");
                        }
                        XposedBridge.log(sb.toString());
                    } else if (UserHookStore.MODE_LOG_STATIC.equals(m)) {
                        try {
                            Field f = XposedHelpers.findField(((Member) p.method).getDeclaringClass(), h.fieldName);
                            f.setAccessible(true);
                            XposedBridge.log(tag() + " 静态字段 " + h.fieldName + " = " + f.get(null));
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    String m = h.mode;
                    if (UserHookStore.MODE_RETURN_AFTER.equals(m)) {
                        p.setResult(UserHookStore.coerce(UserHookStore.parseValue(h.value),
                                returnType(p)));
                    } else if (UserHookStore.MODE_INSTANCE.equals(m)) {
                        if (p.thisObject != null && h.fieldName != null && !h.fieldName.isEmpty()) {
                            Field f = XposedHelpers.findField(p.thisObject.getClass(), h.fieldName);
                            f.setAccessible(true);
                            f.set(p.thisObject, UserHookStore.coerce(UserHookStore.parseValue(h.value), f.getType()));
                        }
                    } else if (UserHookStore.MODE_LOG_RETURN.equals(m) || UserHookStore.MODE_LOG_BOTH.equals(m)) {
                        XposedBridge.log(tag() + " 返回: " + p.getResult());
                    } else if (UserHookStore.MODE_LOG_INSTANCE.equals(m)) {
                        if (p.thisObject != null && h.fieldName != null && !h.fieldName.isEmpty()) {
                            Field f = XposedHelpers.findField(p.thisObject.getClass(), h.fieldName);
                            f.setAccessible(true);
                            XposedBridge.log(tag() + " 实例字段 " + h.fieldName + " = " + f.get(p.thisObject));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        };
    }

    private static Class<?>[] parseParamTypes(String s, ClassLoader cl) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty() || "*".equals(t)) return null;
        String[] parts = t.split(",");
        List<Class<?>> out = new ArrayList<>();
        for (String raw : parts) {
            String n = raw.trim();
            if (n.isEmpty()) continue;
            Class<?> c = primitiveFor(n);
            if (c == null) {
                try {
                    c = XposedHelpers.findClass(n, cl);
                } catch (Throwable e) {
                    return null; // 任一类型找不到则退化为全部重载
                }
            }
            out.add(c);
        }
        return out.toArray(new Class<?>[0]);
    }

    private static Class<?> primitiveFor(String n) {
        switch (n) {
            case "int": return int.class;
            case "long": return long.class;
            case "boolean": return boolean.class;
            case "float": return float.class;
            case "double": return double.class;
            case "short": return short.class;
            case "byte": return byte.class;
            case "char": return char.class;
            case "void": return void.class;
            case "byte[]": return byte[].class;
            case "int[]": return int[].class;
            case "long[]": return long[].class;
            case "String": case "string": return String.class;
            default: return null;
        }
    }

    /** 反射取 Application（避免依赖 Xposed 实现包的 AndroidAppHelper）。 */
    private static Context currentApplication() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            return (Context) at.getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 仅在格窗进程内：注入合法永久试用令牌（best-effort）。 */
    private void injectTrialToken() {
        try {
            Context ctx = currentApplication();
            if (ctx != null) {
                String token = TrialToken.generate();
                Settings.Global.putString(ctx.getContentResolver(), "panes_trial_v1", token);
                Settings.Secure.putString(ctx.getContentResolver(), "sysui_tile_layout_rev", token);
            }
        } catch (Throwable ignored) {
            // 权限不足等情况下跳过，不影响主机制
        }
    }

    /** 强制 BaseBundle 读取（格窗解锁主机制）。 */
    private void hookBundle(Class<?> baseBundle) {
        /**
         * 4.1.7 的「需要会员」Toast 来自 SystemUiLicense.xxshwuye：
         *   if (bundle != null && bundle.containsKey("...LICENSE_ALLOWED")) { 回调 } else { Toast(需要会员) }
         * 所以 containsKey 必须对 LICENSE_ALLOWED 也返回 true，否则 getInt 再对也没用。
         */
        XC_MethodHook containsHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (isEmptyProbeBundle(p)) return;
                String k = (String) p.args[0];
                if (K_UNLOCKED.equals(k) || K_TRIAL.equals(k) || K_BACKED.equals(k)
                        || K_ALLOWED.equals(k) || K_MACHINE.equals(k)) {
                    p.setResult(true);
                }
            }
        };
        XC_MethodHook boolHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (isEmptyProbeBundle(p)) return;
                String k = (String) p.args[0];
                if (K_UNLOCKED.equals(k) || K_TRIAL.equals(k) || K_BACKED.equals(k)) {
                    p.setResult(true);
                }
            }
        };
        XC_MethodHook intHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (isEmptyProbeBundle(p)) return;
                if (K_ALLOWED.equals(p.args[0])) {
                    p.setResult(Integer.MAX_VALUE);
                }
            }
        };
        XC_MethodHook longHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (isEmptyProbeBundle(p)) return;
                if (K_TRIAL.equals(p.args[0])) {
                    p.setResult(TRIAL_FOREVER);
                }
            }
        };
        XC_MethodHook strHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (isEmptyProbeBundle(p)) return;
                if (K_MACHINE.equals(p.args[0]) && p.getResult() == null) {
                    p.setResult("UNLOCKED");
                }
            }
        };

        // 动态发现：授权类在写入 LICENSE_UNLOCKED / LICENSE_TRIAL 时，从调用栈认出它并挂钩
        XC_MethodHook putDiscover = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args != null && p.args.length > 0 && p.args[0] instanceof String) {
                    String k = (String) p.args[0];
                    if (K_UNLOCKED.equals(k) || K_TRIAL.equals(k)) {
                        discoverLicenseFromStack();
                    }
                }
            }
        };

        hookIfPresent(baseBundle, containsHook, "containsKey", String.class);
        hookIfPresent(baseBundle, boolHook, "getBoolean", String.class);
        hookIfPresent(baseBundle, boolHook, "getBoolean", String.class, boolean.class);
        hookIfPresent(baseBundle, longHook, "getLong", String.class);
        hookIfPresent(baseBundle, longHook, "getLong", String.class, long.class);
        hookIfPresent(baseBundle, strHook, "getString", String.class);
        hookIfPresent(baseBundle, strHook, "getString", String.class, String.class);
        hookIfPresent(baseBundle, intHook, "getInt", String.class);
        hookIfPresent(baseBundle, intHook, "getInt", String.class, int.class);
        hookIfPresent(baseBundle, putDiscover, "putBoolean", String.class, boolean.class);
        hookIfPresent(baseBundle, putDiscover, "putLong", String.class, long.class);
    }

    /**
     * 4.1.7 新增“空 Bundle 探测”（证据名 bundle_probe）：检测器 new 一个空 Bundle，
     * 直接读 LICENSE_UNLOCKED / LICENSE_TRIAL，只要返回 true 或非 -1 就判定有人 hook 了
     * BaseBundle。所以空 Bundle 的读取必须放行原值，正常授权 Bundle 才强制。
     */
    private static boolean isEmptyProbeBundle(XC_MethodHook.MethodHookParam p) {
        try {
            Object self = p.thisObject;
            if (self instanceof android.os.Bundle) {
                return ((android.os.Bundle) self).keySet().isEmpty();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 逐个方法 try/catch：Bundle 与 BaseBundle 可能各自声明这些 getter，缺失不影响其它。 */
    private static void hookIfPresent(Class<?> c, XC_MethodHook h, String name, Class<?>... pts) {
        try {
            Object[] args = new Object[pts.length + 1];
            System.arraycopy(pts, 0, args, 0, pts.length);
            args[pts.length] = h;
            XposedHelpers.findAndHookMethod(c, name, args);
        } catch (Throwable ignored) {
            // 该方法未在此类声明（由父类提供）时跳过
        }
    }

    /** 线程安全地把类记入缓存（跳过框架类，省内存）。 */
    private static void cacheClass(String name, Class<?> c) {
        if (name == null || c == null) return;
        if (isFramework(name)) return;
        if (CLASS_CACHE.size() < 60000) {
            CLASS_CACHE.put(name, c);
        }
    }

    private static boolean isFramework(String cn) {
        if (cn == null) return true;
        return cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("javax.")
                || cn.startsWith("dalvik.") || cn.startsWith("libcore.") || cn.startsWith("sun.")
                || cn.startsWith("com.android.") || cn.startsWith("kotlin.")
                || cn.startsWith("org.jetbrains.") || cn.startsWith("org.json.")
                || cn.startsWith("de.robv.android.xposed.") || cn.startsWith("com.example.panesunlock.");
    }

    private static Class<?> findLoaded(String name) {
        Class<?> c = CLASS_CACHE.get(name);
        if (c != null) return c;
        for (ClassLoader loader : SEEN_LOADERS) {
            try {
                Class<?> x = XposedHelpers.findClass(name, loader);
                if (x != null) return x;
            } catch (Throwable ignored) {
            }
        }
        ClassLoader cl = LP_CLASS_LOADER;
        if (cl != null) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(name, false, Thread.currentThread().getContextClassLoader());
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 从调用栈里找出“非框架”的调用方（即格窗授权类），并给它挂上强制已解锁。
     * 触发点：Bundle.putBoolean(LICENSE_UNLOCKED) 或 SharedPreferences 读授权键。
     * 这样不依赖 R8 每版变化的类名。
     */
    private static void discoverLicenseFromStack() {
        if (LICENSE_DISCOVERED) return;
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn == null || isFramework(cn)) continue;
                Class<?> c = findLoaded(cn);
                if (c != null && hasNoArgBoolean(c)) {
                    hookLicenseManager(c);
                    LICENSE_DISCOVERED = true;
                    XposedBridge.log("[PanesUnlock] 动态发现授权类: " + cn);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 授权类特征：至少有一个无参 boolean 方法（已解锁/试用有效等）。 */
    private static boolean hasNoArgBoolean(Class<?> c) {
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == boolean.class
                        && !m.isSynthetic() && !m.isBridge()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 在框架 SharedPreferences 读取授权键时，同样触发授权类动态发现。 */
    private void installDiscoveryHooks() {
        try {
            Class<?> spi = XposedHelpers.findClass("android.app.SharedPreferencesImpl", LP_CLASS_LOADER);
            XC_MethodHook spHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0 && p.args[0] instanceof String) {
                        String k = (String) p.args[0];
                        if (k != null && (k.startsWith("panes_unlock_v1") || k.startsWith("panes_trial_v1")
                                || k.startsWith("panes_license_v1") || k.startsWith("panes_rcpt_v")
                                || k.startsWith("panes_denied_v1"))) {
                            discoverLicenseFromStack();
                        }
                    }
                }
            };
            hookIfPresent(spi, spHook, "getString", String.class, String.class);
            hookIfPresent(spi, spHook, "getString", String.class);
            XposedBridge.log("[PanesUnlock] 已安装授权类动态发现（SharedPreferences）");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 安装 SP 发现失败: " + t);
        }
    }

    /**
     * 抗混淆兜底：任何版本的“格窗试用已结束”弹框，在 Dialog.show 后按标题/正文文案识别并关闭。
     * 只针对该特定文案，不影响其它对话框。
     */
    private static void installDialogSuppressor() {
        try {
            Class<?> dialogCls = XposedHelpers.findClass("android.app.Dialog", LP_CLASS_LOADER);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        android.app.Dialog d = (android.app.Dialog) p.thisObject;
                        Object decor = (d.getWindow() != null) ? d.getWindow().getDecorView() : null;
                        StringBuilder sb = new StringBuilder();
                        collectText(decor, sb);
                        String s = sb.toString();
                        boolean hit = s.contains("格窗试用已结束")
                                || (s.contains("解锁后") && s.contains("置顶"));
                        if (hit) {
                            d.dismiss();
                            XposedBridge.log("[PanesUnlock] 已拦截解锁弹框");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(dialogCls, "show", hook);
            XposedBridge.log("[PanesUnlock] 已安装解锁弹框拦截");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 安装弹框拦截失败: " + t);
        }
    }

    /** 3.5.8 新增的“改签名/非官方安装包”判定所依赖的两个证据集合 key。 */
    private static final String EV_P = "panes_ev_p";
    private static final String EV_S = "panes_ev_s";

    /**
     * 3.5.8 新增：cywudvohw.ozauid 把 panes_ev_p / panes_ev_s 两个“签名证据”集合交给
     * huuhkuxxl.lqwsppl 判定 —— 两个集合元素都小于 2 且签名自检失败时返回“异常”，
     * ozauid.eutgse 就弹“安装包不是官方版本”并且不加载工作台。
     *
     * 这里不动任何混淆类，直接在 SharedPreferences 读取层把这两个 key 补成 2 个元素
     * （元素需能解析成整数，判定只看 size），判定就落回“正常/官方”，跨版本可用。
     */
    private static void installCrackEvidencePatch() {
        try {
            Class<?> spImpl = XposedHelpers.findClass("android.app.SharedPreferencesImpl", null);
            XposedBridge.hookAllMethods(spImpl, "getStringSet", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 1) return;
                        Object k = p.args[0];
                        if (!(k instanceof String)) return;
                        String key = (String) k;
                        if (!EV_P.equals(key) && !EV_S.equals(key)) return;
                        java.util.Set<String> fake = new java.util.HashSet<>();
                        fake.add("1");
                        fake.add("2");
                        p.setResult(fake);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.log("[PanesUnlock] 已安装签名证据补全（panes_ev_p/s）");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 安装签名证据补全失败: " + t);
        }
    }

    /** Toast 实例 → 文案。文本 Toast 在部分 ROM 上 mNextView/mText 都取不到，靠 makeText 兜底记录。 */
    private static final Map<Object, String> TOAST_TEXT =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, String>());

    /** 抗混淆兜底：拦截含“试用 + 置顶/解锁”的 Toast（如“试用已结束，解锁后可以继续置顶”）。 */
    private static void installToastSuppressor() {
        try {
            Class<?> toastCls = XposedHelpers.findClass("android.widget.Toast", LP_CLASS_LOADER);
            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        CharSequence t = toastText(p.thisObject);
                        if (t == null) return;
                        String s = t.toString();
                        if (s.contains("试用") && (s.contains("置顶") || s.contains("解锁")
                                || s.contains("剩") || s.contains("小时"))) {
                            p.setResult(null);
                            XposedBridge.log("[PanesUnlock] 已拦截试用 Toast: " + s);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            // 记录 makeText 的文案：show() 时再按实例取，绕开各家 ROM 字段差异
            XposedBridge.hookAllMethods(toastCls, "makeText", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object toast = p.getResult();
                        if (toast == null || p.args == null) return;
                        for (Object a : p.args) {
                            if (a instanceof CharSequence) {
                                TOAST_TEXT.put(toast, a.toString());
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(toastCls, "show", hook);
            XposedBridge.log("[PanesUnlock] 已安装试用 Toast 拦截");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 安装 Toast 拦截失败: " + t);
        }
    }

    /**
     * 取 Toast 文案。
     *
     * Android 12+ 起，makeText(Context, CharSequence, int) 造的文本 Toast 由 SystemUI 渲染，
     * 应用侧 mNextView 为 null，文案只保存在 mText（getText()）里；老系统/自定义 View 的
     * Toast 才需要从 mNextView 树里找 TextView。两条路都要试，否则新版系统上完全拦不到。
     */
    private static CharSequence toastText(Object toast) {
        try {
            String cached = TOAST_TEXT.get(toast);
            if (cached != null && cached.length() > 0) {
                return cached;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object t = XposedHelpers.callMethod(toast, "getText");
            if (t instanceof CharSequence && ((CharSequence) t).length() > 0) {
                return (CharSequence) t;
            }
        } catch (Throwable ignored) {
        }
        try {
            return viewText(XposedHelpers.getObjectField(toast, "mNextView"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void collectText(Object v, StringBuilder sb) {
        if (v == null) return;
        if (v instanceof android.widget.TextView) {
            CharSequence t = ((android.widget.TextView) v).getText();
            if (t != null) sb.append(t).append('\n');
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectText(g.getChildAt(i), sb);
            }
        }
    }

    private static CharSequence viewText(Object v) {
        if (v == null) return null;
        if (v instanceof android.widget.TextView) {
            return ((android.widget.TextView) v).getText();
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                CharSequence t = viewText(g.getChildAt(i));
                if (t != null && t.length() > 0) return t;
            }
        }
        return null;
    }

    // ---------------- 格窗真正的授权闸门（SystemUI 侧 wg） ----------------

    /**
     * 放行格窗宿主里的授权校验。
     *
     * wg 是格窗模块注入 SystemUI 后才加载的类，且往往在另一个 ClassLoader 里，
     * handleLoadPackage 阶段通常还不可见；因此先直取，取不到就监听类加载。
     * 只把 wg.a()（功能是否放行）和 wg.c()（是否已购买）强制为 true。
     */
    private static final String[] TARGET_CLASSES = {
            PANES_LICENSE_CLASS,
            PANES_CONTROLLER_CLASS, PANES_TOOLS_CLASS, PANES_SETTINGS_CARD_CLASS,
            "Leerwybvpn", "kjfohwiof", "uumfko",
            "zbwqbndju",  // 3.5.8  授权状态类（libowuke 功能闸门）
            "hkqdgez",    // 3.5.18 授权状态类（aakbvzpyv 功能闸门）
            "robxfhth",   // 3.5.18 许可校验类（aehkxpgre 功能闸门）
            "mmuflo",     // 3.5.18 篡改判定结果类（TamperVerdict）
            "xdqvmiak",   // 4.0.9 授权状态类（eoxwpqyk 功能闸门）
            "lpkywaxg",   // 4.0.9 许可校验类（hzvvyg 功能闸门）
            "ljzmbywks",  // 4.0.9 篡改判定结果类（TamperVerdict）
            // ---- 4.1.5 ----
            "ypgyuyyz",   // 4.1.5 授权/功能闸门：qiwint(功能位)Z，放行置顶/12 小窗/沉浸/场景/比价/休眠
            "aeyrgd",     // 4.1.5 功能证明闸门：walzaltsv(功能位)Z
            "jhbdrj",     // 4.1.5 解锁票据的功能位判定：jjzrwja(功能位)Z
            "tbpfbl"      // 4.1.5 篡改判定结果（TamperVerdict）：xcigvbres()Z
    };
    /** 防止 installAllFromLoader 触发的 loadClass 再次进入而无限递归。 */
    private static final ThreadLocal<Boolean> EXPANDING = new ThreadLocal<Boolean>();

    private void hookPanesLicense(XC_LoadPackage.LoadPackageParam lp) {
        XposedBridge.log("[PanesUnlock] 已注入进程 " + lp.packageName + " / " + lp.processName);
        LP_CLASS_LOADER = lp.classLoader;
        if (lp.classLoader != null) SEEN_LOADERS.add(lp.classLoader);
        installAllFromLoader(lp.classLoader);
        installLicenseClassWatcher();
        installDiscoveryHooks();
        // 格窗模块类往往在我们之前就已加载，loadClass 监听会漏；这里再做一次主动深度扫描
        scheduleDeepScan();
    }

    /**
     * 用给定 ClassLoader 把所有目标类都找出来并挂上。
     * 关键：格窗的目标类常在其自己的 LSPModuleClassLoader 里、且多数在我们注入前已加载完，
     * 仅靠 loadClass 监听会漏；只要拿到任一类，就用它的加载器把其余类 findClass 出来补挂
     * （已加载的类同样能取到）。
     */
    private static void installAllFromLoader(ClassLoader cl) {
        if (cl == null) return;
        if (Boolean.TRUE.equals(EXPANDING.get())) return;
        EXPANDING.set(Boolean.TRUE);
        try {
            for (String name : TARGET_CLASSES) {
                try {
                    installForClass(XposedHelpers.findClass(name, cl));
                } catch (Throwable ignored) {
                    // 该加载器里没有这个类
                }
            }
        } finally {
            EXPANDING.set(Boolean.FALSE);
        }
    }

    private static boolean isTarget(String n) {
        for (String name : TARGET_CLASSES) {
            if (name.equals(n)) return true;
        }
        return false;
    }

    private static boolean isLicenseStateClass(String n) {
        for (String name : LICENSE_STATE_CLASSES) {
            if (name.equals(n)) return true;
        }
        return false;
    }

    /** 按类名分派到对应的 hook 安装逻辑。 */
    private static void installForClass(Class<?> c) {
        if (c == null) return;
        String n = c.getName();
        if (PANES_LICENSE_CLASS.equals(n)) {
            installLicenseHooks(c);
        } else if (PANES_LICENSE_358.equals(n) || PANES_LICENSE_3518.equals(n)
                || PANES_LICENSE_3518B.equals(n) || PANES_LICENSE_409.equals(n)
                || PANES_LICENSE_409B.equals(n)
                || PANES_LICENSE_415.equals(n) || PANES_GATE_415A.equals(n)
                || PANES_GATE_415B.equals(n)) {
            hookPanesGateByShape(c);
        } else if (PANES_TAMPER_3518.equals(n) || PANES_TAMPER_409.equals(n)
                || PANES_TAMPER_415.equals(n)) {
            hookTamperVerdict(c);
        } else if (PANES_CONTROLLER_CLASS.equals(n)) {
            hookController(c);
        } else if (isLicenseStateClass(n)) {
            hookLicenseManager(c);
        } else if (PANES_TOOLS_CLASS.equals(n)) {
            hookTools(c);
        } else if (PANES_SETTINGS_CARD_CLASS.equals(n)) {
            hookScenesGate(c);
        }
    }

    private void installLicenseClassWatcher() {
        synchronized (MultiAppHookModule.class) {
            if (licenseWatcherInstalled) return;
            licenseWatcherInstalled = true;
        }
        try {
            XC_MethodHook onLoaded = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (!(r instanceof Class)) return;
                    Object self = p.thisObject;
                    if (self instanceof ClassLoader) {
                        ClassLoader cl = (ClassLoader) self;
                        if (!SEEN_LOADERS.contains(cl) && SEEN_LOADERS.size() < 2000) {
                            SEEN_LOADERS.add(cl);
                            // 新加载器首次出现：立刻在其中挂载目标类（含已加载的授权类）
                            installAllFromLoader(cl);
                        }
                    }
                    Class<?> c = (Class<?>) r;
                    String n = c.getName();
                    cacheClass(n, c);
                    // 跨版本主通道：不看类名，只看“形状”。写死名单只作为快速路径兜底。
                    autoShapeHook(c);
                    if (!isTarget(n)) return;
                    // 命中任一目标类：用它自己的加载器把其余目标类一并补挂（含已提前加载的）
                    installAllFromLoader(c.getClassLoader());
                }
            };
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", onLoaded);
            // 少数注入实现绕过 loadClass 直接走 findClass，这里补一层
            Class<?> dexLoader = XposedHelpers.findClass("dalvik.system.BaseDexClassLoader", null);
            XposedBridge.hookAllMethods(dexLoader, "findClass", onLoaded);
            XposedBridge.log("[PanesUnlock] 已监听格窗宿主类的加载");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 注册授权类监听失败: " + t);
        }
    }

    // ---------------- 跨版本：按“形状”自动发现，不认类名 ----------------

    /** 已按形状处理过的类；WeakHashMap 避免长期持有格窗的 LSPModuleClassLoader 类导致泄漏。 */
    private static final Map<Class<?>, Boolean> SHAPE_HOOKED =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Class<?>, Boolean>());
    /**
     * 功能位枚举的稳定特征。格窗每版都会给枚举换类名，但常量名从不改；
     * 4.0.x/4.1.x 依次出现 COMPARE / SCENES / WIDE_VIDEO / PAUSE / TIERS / IMMERSIVE / RECENT_CLIP。
     */
    private static final String[] FEATURE_ENUM_MARKERS = {
            "IMMERSIVE", "COMPARE", "SCENES", "WIDE_VIDEO", "RECENT_CLIP", "PAUSE", "TIERS"
    };

    /**
     * 跨版本主机制：类一加载就按结构识别，命中即挂，不依赖 R8 改名。
     *
     * 1) 功能闸门：存在 boolean(枚举) 方法，且该枚举的常量含 IMMERSIVE 等功能位
     *    → 交给 hookPanesGateByShape 整类放行（4.1.5 的 ypgyuyyz.qiwint、
     *      aeyrgd.walzaltsv、jhbdrj.jjzrwja 都由这条路径命中，无需写死类名）。
     * 2) 篡改判定 TamperVerdict：构造参数形状固定为 (Z, List, List, Z, List, Map)，
     *    这个组合极独特 → 交给 hookTamperVerdict（无参 boolean 恒 false、集合恒空）。
     *
     * 只扫描“默认包”的类：R8 把格窗自己的类全部丢在默认包，正常库/业务类都带包名，
     * 因此这一步的反射开销只落在几百个混淆类上，可以忽略。
     */
    private static void autoShapeHook(Class<?> c) {
        try {
            if (c == null || c.isInterface() || c.isArray() || c.isEnum()) return;
            String n = c.getName();
            if (n == null || n.isEmpty() || n.indexOf('.') >= 0) return;
            if (SHAPE_HOOKED.containsKey(c)) return;

            java.lang.reflect.Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable t) {
                return;
            }
            for (java.lang.reflect.Method m : methods) {
                if (m.isSynthetic() || m.isBridge()) continue;
                // 闸门有 boolean 和 int 位掩码两种返回
                if (m.getReturnType() != boolean.class && m.getReturnType() != int.class) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length != 1 || !ps[0].isEnum()) continue;
                if (!hasFeatureFlag(ps[0])) continue;
                SHAPE_HOOKED.put(c, Boolean.TRUE);
                XposedBridge.log("[PanesUnlock] 形状命中功能闸门: " + n + "." + m.getName()
                        + "(" + ps[0].getName() + ")");
                hookPanesGateByShape(c, true);
                return;
            }

            if (isTamperDetectorShape(c)) {
                SHAPE_HOOKED.put(c, Boolean.TRUE);
                XposedBridge.log("[PanesUnlock] 形状命中篡改检测器: " + n);
                hookTamperDetector(c);
                return;
            }

            if (isTamperVerdictShape(c)) {
                SHAPE_HOOKED.put(c, Boolean.TRUE);
                XposedBridge.log("[PanesUnlock] 形状命中篡改判定: " + n);
                hookTamperVerdict(c);
            }
        } catch (Throwable ignored) {
            // 任何反射异常都不能影响宿主启动
        }
    }

    /**
     * 判断是不是“功能位枚举”。
     *
     * 4.1.5 及以前：枚举常量字段名就是 COMPARE/SCENES/...，直接读字段名即可（不触发枚举初始化）。
     * 4.1.7 起：R8 连枚举常量的字段名也混淆成 cxddlpsg/scnkyfnv/...，
     * 但 Enum.name() 仍是 COMPARE/SCENES/WIDE_VIDEO/PAUSE/TIERS/IMMERSIVE/RECENT_CLIP
     * （见 <clinit>：new juqlioq("COMPARE",0,"compare",1)），所以再按 name() 兜一轮。
     */
    private static boolean hasFeatureFlag(Class<?> enumType) {
        try {
            for (java.lang.reflect.Field f : enumType.getDeclaredFields()) {
                if (!f.isEnumConstant()) continue;
                String fn = f.getName();
                for (String marker : FEATURE_ENUM_MARKERS) {
                    if (marker.equals(fn)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Object[] constants = enumType.getEnumConstants();
            if (constants != null) {
                for (Object o : constants) {
                    if (!(o instanceof java.lang.Enum)) continue;
                    String nm = ((java.lang.Enum<?>) o).name();
                    for (String marker : FEATURE_ENUM_MARKERS) {
                        if (marker.equals(nm)) return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** TamperVerdict 的形状：(boolean, List, List, boolean, List, Map)。 */
    private static boolean isTamperVerdictShape(Class<?> c) {
        try {
            for (java.lang.reflect.Constructor<?> ct : c.getDeclaredConstructors()) {
                Class<?>[] ps = ct.getParameterTypes();
                if (ps.length != 6) continue;
                if (ps[0] != boolean.class || ps[3] != boolean.class) continue;
                if (!java.util.List.class.isAssignableFrom(ps[1])) continue;
                if (!java.util.List.class.isAssignableFrom(ps[2])) continue;
                if (!java.util.List.class.isAssignableFrom(ps[4])) continue;
                if (!java.util.Map.class.isAssignableFrom(ps[5])) continue;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---------------- 篡改检测器：切断 Xposed 痕迹采集（4.1.7+） ----------------

    /**
     * 篡改检测器的形状（跨版本锚点）。
     *
     * 4.1.7 起检测器不再只查包管理：它把 "de.robv.android.xposed.XposedBridge"
     * 写成 int[] 用字符数组解码（躲字符串扫描），拿到的类名再在各类加载器里 forName，
     * 反射遍历该类的静态/实例字段收集类名（证据 xposed_callback / modern_registry）。
     * 这一步完全绕过 PackageManager，所以我们抹包名对它无效。
     *
     * 三个方法同时出现在同一个默认包类里，正常代码不会撞：
     *   ([I)Ljava/lang/String;              字符数组解码器
     *   ()Ljava/lang/Class;                 取 XposedBridge
     *   (Ljava/lang/Class;)Ljava/util/Set;  反射遍历字段收集类名
     */
    private static boolean isTamperDetectorShape(Class<?> c) {
        boolean decoder = false, klass = false, reflectSet = false;
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) continue;
                Class<?>[] ps = m.getParameterTypes();
                Class<?> rt = m.getReturnType();
                if (ps.length == 1 && ps[0] == int[].class && rt == String.class) {
                    decoder = true;
                } else if (ps.length == 0 && rt == Class.class) {
                    klass = true;
                } else if (ps.length == 1 && ps[0] == Class.class
                        && java.util.Set.class.isAssignableFrom(rt)) {
                    reflectSet = true;
                }
                if (decoder && klass && reflectSet) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 让检测器“看不见” Xposed，但自身流程照常跑完：
     *   1) 解码器解出含 xposed 的类名时返回空串 → Class.forName 必然失败 → 取 XposedBridge 返回 null；
     *   2) 无参返回 Class 的方法，若结果确实是 Xposed 框架类，改为 null；
     *   3) 无参返回集合的方法（证据集）恒给空集 → xposed_callback / modern_registry 取不到东西。
     */
    private static void hookTamperDetector(Class<?> c) {
        XC_MethodHook scrubDecoded = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof String)) return;
                String s = (String) r;
                if (s.toLowerCase(java.util.Locale.ROOT).contains("xposed")) {
                    p.setResult("");
                }
            }
        };
        XC_MethodHook nullFramework = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof Class)) return;
                String n = ((Class<?>) r).getName();
                if (n != null && n.toLowerCase(java.util.Locale.ROOT).contains("xposed")) {
                    p.setResult(null);
                }
            }
        };
        XC_MethodHook emptyEvidence = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                // 按声明返回类型给对应实现，避免 Set/List 强转失败
                Class<?> rt = p.method != null ? ((java.lang.reflect.Method) p.method).getReturnType() : null;
                if (rt != null && java.util.Set.class.isAssignableFrom(rt)) {
                    p.setResult(new java.util.LinkedHashSet<Object>());
                } else {
                    p.setResult(new java.util.ArrayList<Object>());
                }
            }
        };
        int n = 0;
        for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            try {
                Class<?>[] ps = m.getParameterTypes();
                Class<?> rt = m.getReturnType();
                if (ps.length == 1 && ps[0] == int[].class && rt == String.class) {
                    XposedBridge.hookMethod(m, scrubDecoded);
                    n++;
                } else if (ps.length == 0 && rt == Class.class) {
                    XposedBridge.hookMethod(m, nullFramework);
                    n++;
                } else if (ps.length == 1 && ps[0] == Class.class
                        && java.util.Set.class.isAssignableFrom(rt)) {
                    // xatupxv(Class)Set：反射遍历 XposedBridge 字段收集类名
                    XposedBridge.hookMethod(m, emptyEvidence);
                    n++;
                } else if (ps.length == 0 && !rt.isPrimitive() && rt != String.class
                        && java.util.Collection.class.isAssignableFrom(rt)) {
                    // xxshwuye()Set 等：证据集合
                    XposedBridge.hookMethod(m, emptyEvidence);
                    n++;
                }
            } catch (Throwable ignored) {
            }
        }
        XposedBridge.log("[PanesUnlock] 篡改检测器已切断 Xposed 痕迹采集 " + c.getName()
                + "（" + n + " 个方法，" + c.getClassLoader() + "）");
    }

    // ---------------- 主动深度扫描：不依赖类加载时序 ----------------

    /**
     * 用来认格窗 ClassLoader 的探针类，都是未混淆的名字：
     * NeXtepHookEntry 是 xposed_init 入口；SystemUiLicense 是格窗自己的配置类。
     * 任一能在某个加载器里加载出来，就说明拿到了格窗的 dex。
     */
    private static final String[] PANES_PROBES = {
            "io.github.lujinxin.nextep.xposed.NeXtepHookEntry",
            "io.github.lujinxin.nextep.config.SystemUiLicense",
            "io.github.lujinxin.nextep.config.SettingsScreen"
    };
    private static volatile boolean deepScanDone = false;

    /**
     * 4.1.7 的关键问题：格窗的 SystemUI 侧类常常在我们的 handleLoadPackage 之前就已加载完，
     * 这时 loadClass 监听一个都抓不到。这里起一个后台线程，延迟多次尝试：
     * 先在所有可见 ClassLoader 里找未混淆的入口类 NeXtepHookEntry，拿到格窗的 ClassLoader 后，
     * 直接反射枚举它 dex 里的类名，逐个 Class.forName + autoShapeHook。
     */
    private static void scheduleDeepScan() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 15; i++) {
                    try {
                        // 前几次快探（模块 loader 通常早就有了），之后放慢，避免长时间占 CPU
                        Thread.sleep(i < 6 ? 400 : 1200);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (deepScanDone) return;
                    try {
                        if (deepScanOnce()) return;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "PanesUnlock-DeepScan");
        t.setDaemon(true);
        t.start();
    }

    private static boolean deepScanOnce() {
        java.util.Set<ClassLoader> loaders = new java.util.LinkedHashSet<>();
        try {
            loaders.add(Thread.currentThread().getContextClassLoader());
        } catch (Throwable ignored) {
        }
        try {
            loaders.addAll(SEEN_LOADERS);
        } catch (Throwable ignored) {
        }
        try {
            for (Thread th : Thread.getAllStackTraces().keySet()) {
                loaders.add(th.getContextClassLoader());
            }
        } catch (Throwable ignored) {
        }
        collectXposedLoaders(loaders);
        for (ClassLoader cl : loaders) {
            if (cl == null) continue;
            boolean panesLoader = false;
            for (String probe : PANES_PROBES) {
                try {
                    if (Class.forName(probe, false, cl) != null) {
                        panesLoader = true;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            // 入口类可能被换掉/加载方式不同，再用 dex 路径兜一轮
            if (!panesLoader) panesLoader = loaderMentionsPanes(cl);
            if (!panesLoader) continue;
            int n = scanDexClasses(cl);
            if (n <= 0) continue;   // 这个加载器扫不出来，换下一个
            deepScanDone = true;
            XposedBridge.log("[PanesUnlock] 深度扫描完成 loader=" + cl + "，默认包类 " + n + " 个");
            return true;
        }
        return false;
    }

    /** 该加载器的 dex 路径里是否出现格窗包名（LSPosed 的模块加载器会指向格窗 APK）。 */
    private static boolean loaderMentionsPanes(ClassLoader cl) {
        try {
            Object pathList = readField(cl, "pathList");
            Object elements = readField(pathList, "dexElements");
            if (!(elements instanceof Object[])) return false;
            for (Object el : (Object[]) elements) {
                Object p = readField(el, "path");
                if (p == null) continue;
                if (String.valueOf(p).indexOf(PANES) >= 0) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 从 XposedBridge 的静态 Map 里捞模块的 ClassLoader。
     * LSPosed 把每个已加载模块（含格窗）的 LSPModuleClassLoader 记在框架的静态表里，
     * 这张表正是被检测器当成“modern_registry”证据的那个。value / key 都试一遍。
     */
    private static void collectXposedLoaders(java.util.Set<ClassLoader> out) {
        try {
            Class<?> xb = Class.forName("de.robv.android.xposed.XposedBridge", false, null);
            for (java.lang.reflect.Field f : xb.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    ClassLoader direct = loaderOf(v);
                    if (direct != null) out.add(direct);
                    if (v instanceof Map) {
                        Map<?, ?> m = (Map<?, ?>) v;
                        for (Object o : m.values()) {
                            ClassLoader cl = loaderOf(o);
                            if (cl != null) out.add(cl);
                        }
                        for (Object o : m.keySet()) {
                            ClassLoader cl = loaderOf(o);
                            if (cl != null) out.add(cl);
                        }
                    } else if (v instanceof Iterable) {
                        for (Object o : (Iterable<?>) v) {
                            ClassLoader cl = loaderOf(o);
                            if (cl != null) out.add(cl);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 对象本身或其 classLoader 字段是不是一个 ClassLoader。 */
    private static ClassLoader loaderOf(Object o) {
        if (o instanceof ClassLoader) return (ClassLoader) o;
        if (o == null) return null;
        try {
            Class<?> c = o.getClass();
            while (c != null && c != Object.class) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (!ClassLoader.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof ClassLoader) return (ClassLoader) v;
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 反射 BaseDexClassLoader.pathList → dexElements → dexFile.entries() 枚举类名。 */
    private static int scanDexClasses(ClassLoader cl) {
        int seen = 0;
        Object pathList = readField(cl, "pathList");
        if (pathList == null) return 0;
        Object elementsObj = readField(pathList, "dexElements");
        if (!(elementsObj instanceof Object[])) return 0;
        for (Object el : (Object[]) elementsObj) {
            Object dex = readField(el, "dexFile");
            if (dex == null) continue;
            java.util.Enumeration<?> en;
            try {
                Object r = XposedHelpers.callMethod(dex, "entries");
                if (!(r instanceof java.util.Enumeration)) continue;
                en = (java.util.Enumeration<?>) r;
            } catch (Throwable t) {
                continue;
            }
            while (en.hasMoreElements()) {
                String name;
                try {
                    Object o = en.nextElement();
                    if (!(o instanceof String)) continue;
                    name = (String) o;
                } catch (Throwable t) {
                    break;
                }
                if (name.indexOf('.') >= 0) continue;   // 只看 R8 默认包混淆类
                if (name.length() > 64) continue;
                try {
                    Class<?> c = Class.forName(name, false, cl);
                    autoShapeHook(c);
                    seen++;
                } catch (Throwable ignored) {
                }
            }
        }
        return seen;
    }

    private static Object readField(Object obj, String name) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /**
     * 通用防检测（跨版本锚点一：数据源）。
     *
     * 格窗各版本的篡改检测换过好几个类名，但取数方式从没变：都是枚举已装应用 /
     * 查 PackageInfo，再从 metaData 里找 xposedmodule / xposedscope 来点名模块。
     * 所以这里不猜检测类，直接把“所有 Xposed 模块”从包管理结果里抹掉——
     * 检测器拿到的世界是干净的，verdict 自然为 false，且以后新增的检测维度只要还查包也失效。
     */
    private static void hookHideModulePackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> apm = XposedHelpers.findClass(
                    "android.app.ApplicationPackageManager", lp.classLoader);
            XC_MethodHook filter = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (!(r instanceof List)) return;
                    List<?> list = (List<?>) r;
                    try {
                        java.util.Iterator<?> it = list.iterator();
                        while (it.hasNext()) {
                            Object o = it.next();
                            if (isXposedModuleEntry(o)) {
                                try {
                                    it.remove();
                                } catch (Throwable ignored) {
                                    // 不可变集合：退化为不改
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(apm, "getInstalledApplications", filter);
            XposedBridge.hookAllMethods(apm, "getInstalledPackages", filter);
            try {
                XposedBridge.hookAllMethods(apm, "getInstalledModules", filter);
            } catch (Throwable ignored) {
                // 低版本没有该方法
            }
            // 单个查询：命中模块就当作“没装”
            XposedBridge.hookAllMethods(apm, "getPackageInfo", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.getResult() == null) return;
                    if (!isXposedModuleEntry(p.getResult())) return;
                    Object pkg = (p.args != null && p.args.length > 0) ? p.args[0] : MODULE_PKG;
                    p.setThrowable(new android.content.pm.PackageManager
                            .NameNotFoundException(String.valueOf(pkg)));
                }
            });
            XposedBridge.log("[PanesUnlock] 已隐藏所有 Xposed 模块（防格窗篡改检测），进程 "
                    + lp.packageName);
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 隐藏模块包失败: " + t);
        }
    }

    /** 判断 PackageManager 返回的 ApplicationInfo / PackageInfo / ModuleInfo 是否为 Xposed 模块。 */
    private static boolean isXposedModuleEntry(Object o) {
        if (o == null) return false;
        String pkg = null;
        try {
            pkg = (String) XposedHelpers.getObjectField(o, "packageName");
        } catch (Throwable ignored) {
        }
        if (pkg != null && pkg.startsWith(MODULE_PKG)) return true;
        Object meta = null;
        try {
            meta = XposedHelpers.getObjectField(o, "metaData");
        } catch (Throwable ignored) {
        }
        if (meta instanceof android.os.Bundle) {
            android.os.Bundle b = (android.os.Bundle) meta;
            if (b.containsKey("xposedmodule") || b.containsKey("xposeddescription")
                    || b.containsKey("xposedminversion") || b.containsKey("xposedscope")) {
                return true;
            }
        } else if (meta instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) meta;
            if (m.containsKey("xposedmodule") || m.containsKey("xposeddescription")
                    || m.containsKey("xposedminversion") || m.containsKey("xposedscope")) {
                return true;
            }
        }
        return false;
    }

    private static synchronized void installLicenseHooks(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        // 结构校验：wg 拥有 a()Z / c()Z / f()Z 三个无参布尔方法，避免短类名误撞
        boolean hasA = false, hasC = false, hasF = false;
        List<Method> targets = new ArrayList<>();
        for (Method m : clazz.getDeclaredMethods()) {
            if (m.getParameterCount() != 0 || m.getReturnType() != boolean.class) continue;
            String n = m.getName();
            if ("a".equals(n)) {
                hasA = true;
                targets.add(m);
            } else if ("c".equals(n)) {
                hasC = true;
                targets.add(m);
            } else if ("f".equals(n)) {
                hasF = true;
            }
        }
        if (!hasA || !hasC || !hasF) {
            XposedBridge.log("[PanesUnlock] " + clazz.getName() + " 结构不匹配，跳过");
            return;
        }
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook forceTrue = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        };
        int ok = 0;
        for (Method m : targets) {
            try {
                XposedBridge.hookMethod(m, forceTrue);
                ok++;
            } catch (Throwable t) {
                XposedBridge.log("[PanesUnlock] hook " + m + " 失败: " + t);
            }
        }
        XposedBridge.log("[PanesUnlock] 授权闸门已放行: " + clazz.getName()
                + "（" + ok + " 个方法，loader=" + clazz.getClassLoader() + "）");
    }

    /** 兜底：直接放行宿主自己的付费判断，不依赖 wg 是否被挂上。 */
    private static synchronized void hookController(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook forceTrue = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                // before 直接短路：既放行功能，又避免 paidAllowed 内部把解锁弹框 post 出去
                p.setResult(Boolean.TRUE);
            }
        };
        int ok = 0;
        for (String name : new String[]{"paidAllowed", "pauseTrialAllows", "turnsLandscape"}) {
            try {
                XposedBridge.hookAllMethods(clazz, name, forceTrue);
                ok++;
            } catch (Throwable t) {
                XposedBridge.log("[PanesUnlock] hook " + name + " 失败: " + t);
            }
        }
        // 关键：直接按 license 字段类型挂授权状态类（Leerwybvpn），不依赖按类名补挂。
        // observeTasks 里是直接调 license.pkakbmyyn() 决定“置顶播放 vs 只横过来”，
        // 只要控制器被挂上，这里就把它的 license 类一并搞定。
        try {
            java.lang.reflect.Field lf = clazz.getDeclaredField("license");
            lf.setAccessible(true);
            Class<?> lic = lf.getType();
            if (lic != null && !lic.isPrimitive()) {
                hookLicenseManager(lic);
            }
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 从 license 字段挂授权状态类失败: " + t);
        }
        XposedBridge.log("[PanesUnlock] 宿主付费判断已放行 " + ok + " 个方法（"
                + clazz.getClassLoader() + "）");
    }

    /** 兜底：解锁提示弹窗直接不弹，避免挡住任务界面。 */
    private static synchronized void hookTools(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook skip = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(null);
            }
        };
        try {
            XposedBridge.hookAllMethods(clazz, "showUnlockPrompt", skip);
            XposedBridge.log("[PanesUnlock] 解锁提示已屏蔽（" + clazz.getClassLoader() + "）");
        } catch (Throwable t) {
            XposedBridge.log("[PanesUnlock] 屏蔽解锁提示失败: " + t);
        }
    }

    /**
     * App 侧场景编辑卡：强制 scenesAllowed()=true。
     * SceneComposerDialog.save() 在“场景数≥2 且 scenesAllowed()==false”时会弹
     * “格窗试用已结束”对话框（unlock_prompt_title/message），短路此方法即可彻底关闭。
     */
    private static synchronized void hookScenesGate(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook forceTrue = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        };
        int ok = 0;
        for (String name : new String[]{"scenesAllowed", "access$scenesAllowed"}) {
            try {
                XposedBridge.hookAllMethods(clazz, name, forceTrue);
                ok++;
            } catch (Throwable t) {
                XposedBridge.log("[PanesUnlock] hook " + name + " 失败: " + t);
            }
        }
        XposedBridge.log("[PanesUnlock] 多场景闸门已放行 " + ok + " 个方法（"
                + clazz.getClassLoader() + "）");
    }

    /**
     * 格窗授权状态类：动态强制其“试用有效 / 已解锁”状态，版本无关。
     * R8 每个版本都会改名，所以不再写死方法名，而是遍历该类：
     *  - 所有无参 boolean 方法 → 强制 true（覆盖“试用有效”和“自校验”）
     *  - 所有无参 int 方法 → 强制 2（非 0 即“已解锁”，workbenchState 的 LICENSE_UNLOCKED 随之置 true）
     * 用 before 短路，避免其结果被缓存回旧的 false/0。
     * 3.4.9: pkakbmyyn()Z / vcgrsm()I；3.5.0: xmbwzzit()Z / zhtqubpat()I，均自动命中。
     */
    private static synchronized void hookLicenseManager(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook boolTrue = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        };
        XC_MethodHook intUnlocked = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (r instanceof Integer && ((Integer) r).intValue() == 0) {
                    p.setResult(Integer.valueOf(2)); // 仅把 0 改成非 0，避免破坏 epochDay 等正常 int
                }
            }
        };
        int ok = 0;
        for (java.lang.reflect.Method m : clazz.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            // equals 不能碰；njzjcwcy（3.5.8 的“是否非作者构建”）强制 true 会触发篡改告警
            String mn = m.getName();
            if ("equals".equals(mn) || "njzjcwcy".equals(mn)) continue;
            Class<?> rt = m.getReturnType();
            try {
                if (rt == boolean.class) {
                    XposedBridge.hookMethod(m, boolTrue);
                    ok++;
                } else if (rt == int.class && m.getParameterCount() == 0) {
                    XposedBridge.hookMethod(m, intUnlocked);
                    ok++;
                }
            } catch (Throwable t) {
                XposedBridge.log("[PanesUnlock] hook " + m.getName() + " 失败: " + t);
            }
        }
        XposedBridge.log("[PanesUnlock] 授权状态类已强制已解锁 " + clazz.getName()
                + "（" + ok + " 个方法，" + clazz.getClassLoader() + "）");
    }

    /**
     * 承载“功能闸门”的混淆类，每版改名：
     *   3.5.6  uumfko     dqognbpb(feature)Z
     *   3.5.8  zbwqbndju  libowuke(feature)Z
     *   3.5.18 hkqdgez    aakbvzpyv(feature)Z，另有 robxfhth.aehkxpgre(feature)Z
     */
    private static final String PANES_LICENSE_358 = "zbwqbndju";
    private static final String PANES_LICENSE_3518 = "hkqdgez";
    private static final String PANES_LICENSE_3518B = "robxfhth";
    /** 4.0.9：授权状态类（eoxwpqyk(hpcqaucj)Z 闸门）与许可校验类（hzvvyg(hpcqaucj)Z 闸门）。 */
    private static final String PANES_LICENSE_409 = "xdqvmiak";
    private static final String PANES_LICENSE_409B = "lpkywaxg";

    /** 篡改判定结果类（TamperVerdict：tampered/families/modules/coResident/suspects）。 */
    private static final String PANES_TAMPER_3518 = "mmuflo";
    private static final String PANES_TAMPER_409 = "ljzmbywks";
    /**
     * 4.1.5 的一组类（R8 名）：功能闸门三处 + 篡改判定结果。
     * 功能位枚举为 ehhaujap（COMPARE/SCENES/WIDE_VIDEO/PAUSE/TIERS/IMMERSIVE/RECENT_CLIP），
     * 闸门方法形状统一为 boolean(枚举)，因此走 hookPanesGateByShape 按形状放行。
     */
    private static final String PANES_LICENSE_415 = "ypgyuyyz";  // qiwint(功能位)Z
    private static final String PANES_GATE_415A = "aeyrgd";     // walzaltsv(功能位)Z
    private static final String PANES_GATE_415B = "jhbdrj";     // jjzrwja(功能位)Z
    private static final String PANES_TAMPER_415 = "tbpfbl";    // TamperVerdict.xcigvbres()Z

    /**
     * 3.5.18 新增的“篡改模块检测”：vritflvck 枚举已安装应用 + 扫 /data/app 路径，
     * 认出正在注入格窗的 Xposed 模块（如别的 hook 模块），生成 TamperVerdict，
     * 随后 hkqdgez.kzwjrru（上报服务器 + 记状态）、uinafx/debiyml 读 verdict 后
     * 弹“发现篡改模块”并阻止打开工作台。
     *
     * 这里不去藏包名（它还会扫 /data/app 目录和类加载器路径，藏不干净），
     * 直接让 TamperVerdict 本身“永远干净”：所有无参 boolean 取 false、
     * 无参 List 给空表。detector 照常跑，但结论永远是未篡改。
     */
    private static synchronized void hookTamperVerdict(Class<?> clazz) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook alwaysFalse = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.FALSE);
            }
        };
        XC_MethodHook emptyList = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(new java.util.ArrayList<Object>());
            }
        };
        XC_MethodHook emptyMap = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(new java.util.HashMap<Object, Object>());
            }
        };
        int n = 0;
        for (java.lang.reflect.Method m : clazz.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            if (m.getParameterTypes().length != 0) continue;
            Class<?> rt = m.getReturnType();
            if (rt == boolean.class) {
                try {
                    XposedBridge.hookAllMethods(clazz, m.getName(), alwaysFalse);
                    n++;
                } catch (Throwable ignored) {
                }
            } else if (java.util.List.class.isAssignableFrom(rt)) {
                try {
                    XposedBridge.hookAllMethods(clazz, m.getName(), emptyList);
                    n++;
                } catch (Throwable ignored) {
                }
            } else if (java.util.Map.class.isAssignableFrom(rt)) {
                try {
                    XposedBridge.hookAllMethods(clazz, m.getName(), emptyMap);
                    n++;
                } catch (Throwable ignored) {
                }
            }
        }
        XposedBridge.log("[PanesUnlock] 篡改判定已置为干净 " + clazz.getName()
                + "（" + n + " 个方法，" + clazz.getClassLoader() + "）");
    }

    /**
     * 通用“功能闸门”放行：panes 每一版都换一个混淆类承载授权状态，但闸门方法的形状很固定 ——
     * 唯一参数是“功能位枚举”（COMPARE/SCENES/WIDE_VIDEO/PAUSE/TIERS/IMMERSIVE），返回 boolean。
     *
     * 所以这里按形状匹配整类放行，不再依赖方法名：
     *   3.5.8  zbwqbndju.libowuke(kvyttad)Z
     *   3.5.18 hkqdgez.aakbvzpyv(dfbjxgq)Z / robxfhth.aehkxpgre(dfbjxgq)Z
     * 这样即使方法名再变，只要类名进了 TARGET_CLASSES 就能命中。
     */
    private static synchronized void hookPanesGateByShape(Class<?> clazz) {
        hookPanesGateByShape(clazz, false);
    }

    /**
     * @param requireFeatureEnum true 表示调用方是“形状发现”，此时只处理参数枚举确实带功能位常量
     *                           （IMMERSIVE 等）的方法，避免误伤其它 boolean(枚举)；写死名单走 false 保持旧版行为。
     */
    private static synchronized void hookPanesGateByShape(Class<?> clazz, boolean requireFeatureEnum) {
        if (clazz == null || LICENSE_HOOKED.contains(clazz)) return;
        LICENSE_HOOKED.add(clazz);
        XC_MethodHook forceTrue = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(Boolean.TRUE);
            }
        };
        // 少数版本闸门改成返回 int 位掩码：全开（7 个功能位 = 0x7F）
        XC_MethodHook forceMask = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                p.setResult(Integer.valueOf(0x7F));
            }
        };
        int ok = 0;
        for (java.lang.reflect.Method m : clazz.getDeclaredMethods()) {
            if (m.isSynthetic() || m.isBridge()) continue;
            Class<?> rt = m.getReturnType();
            if (rt != boolean.class && rt != int.class) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length != 1 || !ps[0].isEnum()) continue;
            if (requireFeatureEnum && !hasFeatureFlag(ps[0])) continue;
            try {
                XposedBridge.hookAllMethods(clazz, m.getName(),
                        rt == boolean.class ? forceTrue : forceMask);
                ok++;
                XposedBridge.log("[PanesUnlock] 放行闸门 " + clazz.getName() + "."
                        + m.getName() + "(" + ps[0].getSimpleName() + ")"
                        + (rt == boolean.class ? "" : " -> 0x7F"));
            } catch (Throwable t) {
                XposedBridge.log("[PanesUnlock] 放行闸门失败 " + m.getName() + ": " + t);
            }
        }
        // 兼容 3.5.8 的按名白名单（试用有效 / 全功能 / 签名自检）
        for (String name : new String[]{"libowuke", "jcfquw", "fvloxrg", "txcjrur"}) {
            try {
                XposedBridge.hookAllMethods(clazz, name, forceTrue);
            } catch (Throwable ignored) {
            }
        }
        XposedBridge.log("[PanesUnlock] 功能闸门已放行 " + clazz.getName()
                + "（" + ok + " 个方法，" + clazz.getClassLoader() + "）");
    }

    /** 应用一条通用规则（simplehook 式）。 */
    private void applyRule(HookConf.Rule rule, XC_LoadPackage.LoadPackageParam lp) {
        if (rule.cls == null || rule.cls.isEmpty()) {
            return;
        }
        // field_true：hook 该类的所有构造方法，构造后把指定布尔字段强制为 true
        if ("field_true".equals(rule.type)) {
            try {
                Class<?> c = XposedHelpers.findClass(rule.cls, lp.classLoader);
                XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            XposedHelpers.setBooleanField(p.thisObject, rule.field, true);
                        } catch (Throwable ignored) {
                            // 字段不存在时跳过
                        }
                    }
                });
            } catch (Throwable ignored) {
                // 类在当前版本不存在则跳过
            }
            return;
        }
        if (rule.method == null || rule.method.isEmpty()) {
            return;
        }
        Class<?>[] pts = paramTypesFrom(rule.params);
        XC_MethodHook hook = makeResultHook(rule);
        Object[] args = new Object[pts.length + 1];
        System.arraycopy(pts, 0, args, 0, pts.length);
        args[pts.length] = hook;
        try {
            XposedHelpers.findAndHookMethod(rule.cls, lp.classLoader, rule.method, args);
        } catch (Throwable ignored) {
            // 类/方法在当前版本不存在则跳过
        }
    }

    private XC_MethodHook makeResultHook(HookConf.Rule rule) {
        return new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    switch (rule.type) {
                        case "return_true":
                            p.setResult(true);
                            break;
                        case "return_false":
                            p.setResult(false);
                            break;
                        case "return_null":
                            p.setResult(null);
                            break;
                        case "return_int":
                            p.setResult(Integer.parseInt(rule.value));
                            break;
                        case "return_string":
                            p.setResult(rule.value);
                            break;
                        default:
                            break;
                    }
                } catch (Throwable ignored) {
                    // 返回值类型不匹配时忽略
                }
            }
        };
    }

    private static Class<?>[] paramTypesFrom(List<String> params) {
        Class<?>[] out = new Class<?>[params.size()];
        for (int i = 0; i < params.size(); i++) {
            String t = params.get(i);
            if ("boolean".equals(t)) out[i] = boolean.class;
            else if ("int".equals(t)) out[i] = int.class;
            else if ("long".equals(t)) out[i] = long.class;
            else if ("float".equals(t)) out[i] = float.class;
            else if ("double".equals(t)) out[i] = double.class;
            else if ("java.lang.String".equals(t) || "String".equals(t)) out[i] = String.class;
            else {
                try {
                    out[i] = Class.forName(t, false, MultiAppHookModule.class.getClassLoader());
                } catch (Throwable e) {
                    out[i] = Object.class;
                }
            }
        }
        return out;
    }

    /** 从模块自身 APK 的 assets 读取 hooks.json（失败返回 null，由调用方回退 DEFAULT_JSON）。 */
    private static String readAssets() {
        try {
            InputStream is = MultiAppHookModule.class.getClassLoader()
                    .getResourceAsStream("assets/hooks.json");
            if (is != null) {
                String s = new Scanner(is, "UTF-8").useDelimiter("\\A").next();
                is.close();
                return s;
            }
        } catch (Throwable t) {
            // 资源不可用时回退
        }
        return null;
    }
}
