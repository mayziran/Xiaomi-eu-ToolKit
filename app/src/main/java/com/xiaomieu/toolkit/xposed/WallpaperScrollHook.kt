/*
 * 移植自 HyperOS3ScrollSetter（GPL-3.0）
 * https://github.com/BlizzardAn225/HyperOS3ScrollSetter
 * Copyright (C) 2026 BlizzardAn225
 * 本文件为修改版本：仅保留随屏滚动相关逻辑，修改日期 2026-12-03。
 * 本文件以 GPL-3.0 发布。
 */
package com.xiaomieu.toolkit.xposed

import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.SurfaceHolder
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * 「随屏滚动壁纸」功能移植（源自 HyperOS3ScrollSetter，只保留滚动相关逻辑）。
 *
 * 澎湃 OS3 起官方移除了随屏滚动，并在壁纸进程里强制关闭。这里分三步：
 *  1. 壁纸进程启动后强制 `pref_key_wallpaper_screen_scrolled_span = 1`，并挂观察者写回；
 *  2. OS3：放行 `isOs3AtLeast` / `checkWallpaperScroll`，并让锁屏跟随桌面滚动；
 *  3. OS4：拦截把滚动写回 0、初始化桌面渲染器的滚动标志、去掉 reportSurfaceSize 的宽度钳制。
 *
 * 只在开关打开时由 [HookEntry] 调用 [install]；关闭时不安装任何钩子。
 */
internal object WallpaperScrollHook {

    private const val TAG = HookEntry.TAG
    private const val SCROLL_KEY = "pref_key_wallpaper_screen_scrolled_span"

    private const val WALLPAPER_UTILS = "com.miui.miwallpaper.utils.WallpaperUtils"
    private const val WALLPAPER_APP = "com.miui.miwallpaper.MiWallpaperApplication"
    private const val SYSTEM_BUILD_UTIL = "com.miui.miwallpaper.utils.SystemBuildUtil"
    private const val WALLPAPER_MANAGER = "com.miui.miwallpaper.manager.MiuiWallpaperManager"
    private const val WALLPAPER_CTRL = "com.miui.miwallpaper.manager.WallpaperServiceController"
    private const val SYSTEM_SETTING_UTILS = "com.miui.miwallpaper.utils.SystemSettingUtils"
    private const val SCREEN_UTILS = "com.miui.miwallpaper.utils.ScreenUtils"
    private const val DESKTOP_RENDERER =
        "com.miui.miwallpaper.container.openGL.DesktopAnimImageWallpaperRenderer"
    private const val KEYGUARD_RENDERER =
        "com.miui.miwallpaper.container.openGL.KeyguardAnimImageWallpaperRenderer"
    private const val STREAMING_ENGINE =
        "com.miui.miwallpaper.wallpaperservice.impl.StreamingImageEngineImpl"
    private const val IMAGE_ENGINE =
        "com.miui.miwallpaper.wallpaperservice.impl.ImageEngineImpl"
    private const val ENGINE_WRAPPER =
        "com.miui.miwallpaper.wallpaperservice.UniversalWallpaper\$UniversalEngine"
    private const val ENGINE_SERVICE =
        "com.miui.miwallpaper.wallpaperservice.service.EngineService"
    private const val STREAM_RENDERER =
        "com.miui.miwallpaper.container.openGL.StreamAnimImageWallpaperRenderer"

    @Volatile
    private var observerRegistered = false

    fun install(xp: XposedInterface, cl: ClassLoader) {
        hookApplicationOnCreate(xp, cl)
        if (isOs4Host(cl)) {
            hookScrollWriteGuard(xp, cl, "y")
            hookScrollWriteGuard(xp, cl, "x")
            hookScrollFlagInit(xp, cl)
            hookReportSurfaceSize(xp, cl, DESKTOP_RENDERER, true)
            hookReportSurfaceSize(xp, cl, KEYGUARD_RENDERER, false)
            hookStreamScrollResize(xp, cl)
            installStreamSize(xp, cl)
        } else {
            hookReturning(xp, cl, SYSTEM_BUILD_UTIL, "isOs3AtLeast", false)
            hookCheckWallpaperScroll(xp, cl)
            hookDesktopShowWhenLocked(xp, cl)
        }
    }

    /** 壁纸进程启动后强制滚动开关为 1，并挂观察者防止被系统写回 0。 */
    private fun hookApplicationOnCreate(xp: XposedInterface, cl: ClassLoader) {
        try {
            val onCreate = findMethod(findClass(WALLPAPER_APP, cl), "onCreate")
            xp.hook(onCreate).setId("wallpaper-scroll:app-oncreate").intercept { chain ->
                chain.proceed()
                val ctx = chain.thisObject as? Context
                if (ctx != null) {
                    runCatching {
                        Settings.Secure.putInt(ctx.contentResolver, SCROLL_KEY, 1)
                        registerScrollObserver(ctx)
                    }.onFailure { logError(xp, "force scroll in onCreate failed", it) }
                }
                null
            }
            log(xp, "hooked $WALLPAPER_APP.onCreate")
        } catch (t: Throwable) {
            logError(xp, "hook $WALLPAPER_APP.onCreate failed", t)
        }
    }

    private fun registerScrollObserver(ctx: Context) {
        if (observerRegistered) return
        synchronized(this) {
            if (observerRegistered) return
            val handler = Handler(Looper.getMainLooper())
            ctx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(SCROLL_KEY),
                false,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        runCatching {
                            if (Settings.Secure.getInt(ctx.contentResolver, SCROLL_KEY, -1) != 1) {
                                Settings.Secure.putInt(ctx.contentResolver, SCROLL_KEY, 1)
                            }
                        }
                    }
                },
            )
            observerRegistered = true
        }
    }

    private fun hookReturning(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        methodName: String,
        value: Any,
    ) {
        try {
            val method = findMethod(findClass(className, cl), methodName)
            xp.hook(method).setId("wallpaper-scroll:$methodName").intercept { _ -> value }
            log(xp, "$className.$methodName() -> $value")
        } catch (t: Throwable) {
            logError(xp, "hook $className.$methodName() failed", t)
        }
    }

    private fun hookCheckWallpaperScroll(xp: XposedInterface, cl: ClassLoader) {
        try {
            val method = findMethod(
                findClass(WALLPAPER_MANAGER, cl),
                "checkWallpaperScroll",
                Context::class.java,
            )
            xp.hook(method).setId("wallpaper-scroll:check-scroll").intercept { _ -> null }
            log(xp, "hooked checkWallpaperScroll")
        } catch (t: Throwable) {
            logError(xp, "hook checkWallpaperScroll failed", t)
        }
    }

    private fun hookDesktopShowWhenLocked(xp: XposedInterface, cl: ClassLoader) {
        try {
            val method = findMethod(
                findClass(WALLPAPER_CTRL, cl),
                "setDesktopWallpaperShowWhenLocked",
                Boolean::class.javaPrimitiveType!!,
            )
            xp.hook(method).setId("wallpaper-scroll:show-when-locked").intercept { chain ->
                if (chain.getArg(0) == false) {
                    chain.proceed(arrayOf<Any>(true))
                } else {
                    chain.proceed()
                }
            }
            log(xp, "hooked setDesktopWallpaperShowWhenLocked")
        } catch (t: Throwable) {
            logError(xp, "hook setDesktopWallpaperShowWhenLocked failed", t)
        }
    }

    /** OS4：吞掉把滚动写回 0 的调用。方法名跨构建漂移，x/y 两份都尝试。 */
    private fun hookScrollWriteGuard(xp: XposedInterface, cl: ClassLoader, name: String) {
        val method = runCatching {
            findMethod(findClass(SYSTEM_SETTING_UTILS, cl), name, Int::class.javaPrimitiveType!!)
        }.getOrNull()
        if (method == null) {
            log(xp, "SystemSettingUtils.$name(int) absent, skip")
            return
        }
        try {
            xp.hook(method).setId("wallpaper-scroll:guard-$name").intercept { chain ->
                if (chain.getArg(0) == 0) null else chain.proceed()
            }
            log(xp, "hooked SystemSettingUtils.$name guard")
        } catch (t: Throwable) {
            logError(xp, "hook SystemSettingUtils.$name failed", t)
        }
    }

    /** OS4：桌面渲染器构造后按滚动开关现状直接置标志位（字段运行时名 "d"）。 */
    private fun hookScrollFlagInit(xp: XposedInterface, cl: ClassLoader) {
        try {
            val clazz = findClass(DESKTOP_RENDERER, cl)
            val flag = findField(clazz, "d")
            var count = 0
            for (ctor in clazz.declaredConstructors) {
                val id = count
                try {
                    xp.hook(ctor).setId("wallpaper-scroll:flag-init-$id").intercept { chain ->
                        chain.proceed()
                        runCatching {
                            val renderer = chain.thisObject
                            val ctx = getObjectField(renderer, "mContext") as? Context
                            if (ctx != null &&
                                Settings.Secure.getInt(ctx.contentResolver, SCROLL_KEY, 1) == 1
                            ) {
                                flag.setBoolean(renderer, true)
                            }
                        }
                        null
                    }
                    count++
                } catch (t: Throwable) {
                    logError(xp, "hook renderer ctor failed", t)
                }
            }
            log(xp, "hooked DesktopAnimImageWallpaperRenderer ctors x$count (scroll flag)")
        } catch (t: Throwable) {
            logError(xp, "hook scroll flag init failed", t)
        }
    }

    /**
     * OS4：用 OS3 的无钳制公式替换 reportSurfaceSize。
     * 随屏滚动下，仅当位图等比宽度不足 1.1×屏宽时才扩展到 1.1×屏宽。
     */
    private fun hookReportSurfaceSize(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        desktop: Boolean,
    ) {
        try {
            val clazz = findClass(className, cl)
            val report = findMethod(clazz, "reportSurfaceSize")
            val utilA = findMethod(findClass(WALLPAPER_UTILS, cl), "a")
            val screenA = findMethod(findClass(SCREEN_UTILS, cl), "a", Context::class.java)
            xp.hook(report).setId("wallpaper-scroll:surface:$className").intercept { chain ->
                try {
                    val renderer = chain.thisObject
                    if (utilA.invoke(null) == true) return@intercept chain.proceed()
                    val context = getObjectField(renderer, "mContext") as? Context
                        ?: return@intercept chain.proceed()
                    val screen = screenA.invoke(null, context) as? Rect
                        ?: return@intercept chain.proceed()
                    val texture = getObjectField(renderer, "mTexture")
                        ?: return@intercept chain.proceed()
                    runCatching {
                        findMethod(texture.javaClass, "use", java.util.function.Consumer::class.java)
                            .invoke(texture, null)
                    }
                    val dims = findMethod(texture.javaClass, "getTextureDimensions")
                        .invoke(texture) as? Rect
                        ?: return@intercept chain.proceed()
                    if (dims.width() <= 0 || dims.height() <= 0) return@intercept chain.proceed()
                    val surface = getObjectField(renderer, "mSurfaceSize") as? Rect
                        ?: return@intercept chain.proceed()
                    surface.set(screen)
                    val screenW = surface.width()
                    val screenH = surface.height()
                    val scroll = desktop && isScrollEnabled(renderer, cl)
                    val scale = maxOf(
                        screenW / dims.width().toFloat(),
                        screenH / dims.height().toFloat(),
                    )
                    val scaledW = (dims.width() * scale + 0.5f).toInt()
                    val scaledH = (dims.height() * scale + 0.5f).toInt()
                    val targetW =
                        if (!scroll || scaledW.toDouble() >= screenW * 1.1) scaledW
                        else (screenW * 1.1f).toInt()
                    surface.set(0, 0, targetW, scaledH)
                    Size(targetW, scaledH)
                } catch (t: Throwable) {
                    logError(xp, "reportSurfaceSize replace failed", t)
                    chain.proceed()
                }
            }
            log(xp, "hooked reportSurfaceSize ($className)")
        } catch (t: Throwable) {
            logError(xp, "hook reportSurfaceSize failed ($className)", t)
        }
    }

    /**
     * OS4：流式引擎冷启动不会走“设置变化 → 扩展 surface”的派发，surface 会停在屏幕尺寸，
     * 导致滚动锁定。这里在 surface 就绪后延迟复刻一次 reportSurfaceSize → 重设尺寸。
     */
    private fun hookStreamScrollResize(xp: XposedInterface, cl: ClassLoader) {
        try {
            val engineClass = findClass(STREAMING_ENGINE, cl)
            val method = findMethod(engineClass, "x", SurfaceHolder::class.java)
            xp.hook(method).setId("wallpaper-scroll:stream-resize").intercept { chain ->
                chain.proceed()
                try {
                    val engine = chain.thisObject
                    val handler = getObjectField(engine, "f") as? Handler
                    if (handler != null) {
                        var attempt = 0
                        val retry = object : Runnable {
                            override fun run() {
                                try {
                                    if (resizeStreamSurface(xp, engine)) return
                                    attempt++
                                    if (attempt < 4) handler.postDelayed(this, 800L)
                                } catch (t: Throwable) {
                                    logError(xp, "stream scroll resize retry failed", t)
                                }
                            }
                        }
                        handler.postDelayed(retry, 800L)
                    }
                } catch (t: Throwable) {
                    logError(xp, "schedule stream scroll resize failed", t)
                }
                null
            }
            log(xp, "hooked StreamingImageEngineImpl.x (scroll resize)")
        } catch (t: Throwable) {
            logError(xp, "hook StreamingImageEngineImpl.x failed", t)
        }
    }

    /** @return true = 已按 reportSurfaceSize 重设（或尺寸本就一致，无需重试） */
    private fun resizeStreamSurface(xp: XposedInterface, engine: Any): Boolean {
        val holder = getObjectField(engine, "k") as? SurfaceHolder ?: return false
        val frame = holder.surfaceFrame ?: return false
        if (frame.isEmpty()) return false
        val renderer = getObjectField(engine, "H") ?: return false
        if (getObjectField(renderer, "mTexture") == null) return false
        val size = runCatching {
            findMethod(renderer.javaClass, "reportSurfaceSize").invoke(renderer) as? Size
        }.getOrNull() ?: return true
        val w = maxOf(128, size.width)
        val h = maxOf(128, size.height)
        if (w == frame.width() && h == frame.height()) return true
        val controller = getObjectField(engine, "q") ?: return false
        val ok = runCatching {
            findMethod(
                controller.javaClass,
                "K",
                SurfaceHolder::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ).invoke(controller, holder, w, h, "wsStreamScrollResize")
        }.getOrNull()
        log(xp, "stream scroll resize ${frame.width()}x${frame.height()} -> ${w}x$h K=$ok")
        return ok == true
    }

    /** OS4：让流式渲染器的 reportSurfaceSize 复用桌面渲染器算出的滚动尺寸。 */
    private fun installStreamSize(xp: XposedInterface, cl: ClassLoader) {
        try {
            val streamEngine = findClass(STREAMING_ENGINE, cl)
            val imageEngine = findClass(IMAGE_ENGINE, cl)
            val engineWrapper = findClass(ENGINE_WRAPPER, cl)
            val engineService = findClass(ENGINE_SERVICE, cl)
            val streamRenderer = findClass(STREAM_RENDERER, cl)
            val desktopRenderer = findClass(DESKTOP_RENDERER, cl)
            val rendererField = typedField(streamEngine, "Z", streamRenderer)
            val wrapperField = typedField(imageEngine, "g", engineWrapper)
            val currentEngineField = typedField(engineWrapper, "f", engineService)
            val desktopField = typedField(streamRenderer, "g", desktopRenderer)
            val scrollEnabledField =
                typedField(desktopRenderer, "d", Boolean::class.javaPrimitiveType!!)
            val desktopSize = findMethod(desktopRenderer, "reportSurfaceSize")
            val streamSize = findMethod(streamRenderer, "reportSurfaceSize")
            if (desktopSize.returnType != Size::class.java ||
                streamSize.returnType != Size::class.java
            ) {
                log(xp, "stream scroll size unavailable: renderer method changed")
                return
            }
            val owners = WeakHashMap<Any, WeakReference<Any>>()
            xp.hook(findMethod(streamEngine, "x", SurfaceHolder::class.java))
                .setId("wallpaper-scroll:stream-owner")
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val engine = chain.thisObject
                        val currentRenderer = rendererField.get(engine)
                        if (currentRenderer != null) {
                            synchronized(owners) {
                                owners[currentRenderer] = WeakReference<Any>(engine)
                            }
                        }
                    }
                    result
                }
            xp.hook(streamSize).setId("wallpaper-scroll:stream-size").intercept { chain ->
                try {
                    val currentRenderer = chain.thisObject
                    val engine = synchronized(owners) {
                        owners[currentRenderer]?.get()
                    }
                    if (engine != null && rendererField.get(engine) === currentRenderer) {
                        val owner = wrapperField.get(engine) as? WallpaperService.Engine
                        if (isActiveSharedEngine(owner, engine, currentEngineField)) {
                            val desktopForStream = desktopField.get(currentRenderer)
                            if (desktopForStream != null &&
                                scrollEnabledField.getBoolean(desktopForStream)
                            ) {
                                val size = desktopSize.invoke(desktopForStream) as? Size
                                if (size != null && size.width > 0 && size.height > 0 &&
                                    isActiveSharedEngine(owner, engine, currentEngineField)
                                ) {
                                    return@intercept size
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    logError(xp, "stream scroll size failed", t)
                }
                chain.proceed()
            }
            log(xp, "stream scroll size hook installed")
        } catch (t: Throwable) {
            logError(xp, "stream scroll size hook unavailable", t)
        }
    }

    private fun typedField(owner: Class<*>, name: String, type: Class<*>): Field {
        val field = owner.getDeclaredField(name)
        if (field.type != type) {
            throw NoSuchFieldException("${owner.name}.$name has unexpected type")
        }
        field.isAccessible = true
        return field
    }

    private fun isActiveSharedEngine(
        owner: WallpaperService.Engine?,
        engine: Any,
        currentEngineField: Field,
    ): Boolean {
        if (owner == null || owner.isPreview || owner.wallpaperFlags != 3) return false
        if (currentEngineField.get(owner) !== engine) return false
        val context = runCatching { owner.displayContext }.getOrNull() ?: return false
        val display = context.display ?: return false
        return display.displayId == Display.DEFAULT_DISPLAY
    }

    private fun isScrollEnabled(renderer: Any, cl: ClassLoader): Boolean {
        runCatching { return findField(renderer.javaClass, "d").getBoolean(renderer) }
        runCatching {
            val p = findMethod(findClass(SYSTEM_SETTING_UTILS, cl), "p")
            return p.invoke(null) == true
        }
        return false
    }

    private fun isOs4Host(cl: ClassLoader): Boolean = runCatching {
        findClass(WALLPAPER_UTILS, cl).getDeclaredMethod("a")
        true
    }.getOrDefault(false)

    private fun getObjectField(obj: Any, name: String): Any? =
        findField(obj.javaClass, name).get(obj)

    private fun findClass(name: String, cl: ClassLoader): Class<*> =
        Class.forName(name, false, cl)

    private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method {
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
            }
            c = c.superclass
        }
        throw NoSuchMethodException("${clazz.name}.$name")
    }

    private fun findField(clazz: Class<*>, name: String): Field {
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
            }
            c = c.superclass
        }
        throw NoSuchFieldException("${clazz.name}.$name")
    }

    private fun log(xp: XposedInterface, msg: String) {
        runCatching { xp.log(Log.INFO, TAG, msg) }
    }

    private fun logError(xp: XposedInterface, msg: String, t: Throwable) {
        runCatching { xp.log(Log.ERROR, TAG, msg, t) }
    }
}
