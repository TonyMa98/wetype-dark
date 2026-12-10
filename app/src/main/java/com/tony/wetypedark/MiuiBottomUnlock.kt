package com.tony.wetypedark

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/**
 * 澎湃 OS（HyperOS）「全面屏键盘优化」底栏解锁。
 *
 * 来源：NEORUAA/WeType_UI_Enhanced（AGPL-3.0）里 MIUI/HyperOS 那一套
 * `MainHook` + `MiuiBottomInsetCompensation` 的实现，按我们这台机器的
 * HyperOS 3 / Android 16 的真实签名改写：
 *
 *  - 小米框架把底栏做在 `android.inputmethodservice.InputMethodServiceInjector`
 *    里（实现了 `InputMethodServiceStub` 接口），系统只会给「小米定制输入法」
 *    放行：`isImeSupport(Context)` 返回假 → 不加载 bottom 插件、不显示底栏。
 *  - 所以这里做三件事：
 *      1. 把 `isImeSupport / isCanLoadPlugin / isCanShowMiuiBottom` 全部顶成 true，
 *         并把静态字段 `sIsImeSupport` 写成 1（双保险，别处还有直接读字段的）；
 *      2. `addMiuiBottomView` 返回后登记「全屏占位区 / 输入框 frame / 底栏」三兄弟，
 *         再把底栏染成跟面板一致的颜色（不然它会是系统导航条色，和面板断层）；
 *      3. `InputMethodModuleManager.loadDex` 之后，从真正装载 bottom 插件的
 *         ClassLoader 上挂 `com.miui.inputmethod.InputMethodBottomManager`
 *         的钩子（输入法列表、删除不支持输入法、颜色）。
 *  - 尺寸补偿照抄参考实现：MIUI 已经在底栏里吃掉导航条 inset，微信输入法又自己
 *    在输入框上补了一次 `paddingBottom`，两份叠起来键盘会顶出一条空白。
 *    补偿只在「原来 padding == 导航条高度」时把 padding 归零、并把全屏占位区
 *    改成可伸缩，宿主自己改过值就永久让位（不跟宿主抢布局）。
 *
 * 铁律：
 *  - 只在 `:hld` 里装（Entry.installAttachWatcher 的 HldApplication.attach 时机）；
 *  - 非澎湃（ro.miui.support_miui_ime_bottom != 1）直接不装，ColorOS 上零开销；
 *  - 所有 hook 都包 runCatching，任何一步失败只写 probe 日志，绝不让宿主崩。
 */
internal object MiuiBottomUnlock {

    private const val TAG = "wetype-dark"
    private const val INJECTOR = "android.inputmethodservice.InputMethodServiceInjector"
    private const val INJECTOR_STUB = "android.inputmethodservice.InputMethodServiceStubImpl"
    private const val BOTTOM_MANAGER = "com.miui.inputmethod.InputMethodBottomManager"

    private const val LIVE_FILE = "/data/user/0/com.tencent.wetype/files/wetype-dark.json"

    /** 面板色的兜底值，跟 Entry.DEFAULT_PANEL_COLOR 保持一致 */
    private const val FALLBACK_PANEL = 0xC8E2E2E2.toInt()

    private var ifaceRef: XposedInterface? = null
    private var installed = false
    private var injectorClass: Class<*>? = null
    private var bottomManagerHooked = false
    private var dumpedTree = false
    private var clipboardWindowField: java.lang.reflect.Field? = null
    private var clipboardManagerField: java.lang.reflect.Field? = null
    private var bottomManagerClass: Class<*>? = null
    private var clipboardTreeDumped = false
    private var clipboardWasShowing = false
    private var popupHooksInstalled = false
    private var logoResHooked = false
    private var currentBarColor = 0
    private var lastBarLayoutFix = 0L
    private var clipboardShowAt = 0L
    private var miuiClipAnimMs = 0L
    private var miuiClipInterpolator: android.animation.TimeInterpolator? = null
    private var animatorHooked = false
    private var clipboardPopupDumped = false
    private var clipboardDetailDumped = false

    /** 剪切板两个分类标签的 view id：宿主切标签时会自己重设文字色，要拦回来 */
    private val darkTabIds = HashSet<Int>()

    private var tabTextColorHooked = false

    private val clipboardTabs = ArrayList<android.widget.TextView>()
    private val tabSelectors = HashSet<android.graphics.drawable.Drawable>()
    private var tabGuard: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private var tabGuardInstalled = false
    private var tabDarkMode = false
    private var tabFixCount = 0
    private var guardRoot: java.lang.ref.WeakReference<View>? = null

    /** 剪切板/常用语列表：条目是复用的，得逐帧跟着刷 */
    private var listHost: java.lang.ref.WeakReference<ViewGroup>? = null

    private val frames = WeakHashMap<
        ViewGroup,
        Triple<WeakReference<ViewGroup>, WeakReference<View>, WeakReference<View>>
        >()
    private val compensations = WeakHashMap<ViewGroup, Compensation>()
    private val adjustedContent = WeakHashMap<ViewGroup, WeakReference<View>>()
    private val decorToFrame = WeakHashMap<View, WeakReference<ViewGroup>>()

    // ------------------------------------------------------------------ 安装

    fun install(iface: XposedInterface, cl: ClassLoader) {
        FkLogBridge.d("miui: install() 被调用，supported=${supported()}，已装=$installed")
        if (installed) return
        if (!supported()) {
            FkLogBridge.d("miui: ro.miui.support_miui_ime_bottom != 1，非澎湃，跳过")
            return
        }
        installed = true
        ifaceRef = iface

        val injector = runCatching { Class.forName(INJECTOR, false, cl) }.getOrNull()
            ?: runCatching { Class.forName(INJECTOR_STUB, false, cl) }.getOrNull()
        if (injector == null) {
            FkLogBridge.e("miui: 找不到 $INJECTOR")
            return
        }
        injectorClass = injector
        FkLogBridge.d("miui: 澎湃底栏解锁开始，injector=${injector.name}")

        // 底栏比皮肤早建，第一次上色只能拿到默认亮灰；皮肤真色落地时再刷一遍
        Entry.setPanelWatcher { c, _ ->
            if (c != 0) {
                // 底栏永远跟输入法皮肤走；剪切板弹出时不去染它
                val opaque = 0xFF000000.toInt() or (c and 0x00FFFFFF)
                if (opaque != currentBarColor) {
                    FkLogBridge.d(
                        "miui: 皮肤色落地 " + Integer.toHexString(opaque) +
                            " 当前=" + Integer.toHexString(currentBarColor)
                    )
                    runCatching { paintBottomBar(opaque) }
                        .onFailure { FkLogBridge.e("miui: 皮肤色刷新底栏失败", it) }
                }
            }
        }

        hookSupportFlags(iface, injector)
        hookBottomViewAdded(iface, injector)
        hookLoadDex(iface)
        hookImeLifecycle(iface)
        hookDeleteNotSupport(iface, injector)
        installPopupHooks(iface)
        hookLogoResource(iface)
        installAnimatorProbe(iface)
        FkLogBridge.d("miui: 框架侧钩子安装完成")
    }

    private fun supported(): Boolean = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getDeclaredMethod("get", String::class.java, String::class.java)
        (get.invoke(null, "ro.miui.support_miui_ime_bottom", "0") as? String) == "1"
    }.getOrDefault(false)

    /** 开关每次都现读，用户在模块里关掉后下一次查就不放行（不用重启输入法） */
    private fun enabledNow(): Boolean = runCatching {
        HostConfig.isHyperOs() && HostConfig.miuiBottomBar()
    }.getOrDefault(false)

    // ------------------------------------------------- 1. 放开「只给定制输入法」

    private fun hookSupportFlags(iface: XposedInterface, injector: Class<*>) {
        // 静态字段双保险：-1 未判定 / 0 不支持 / 1 支持
        runCatching {
            val f = injector.getDeclaredField("sIsImeSupport")
            f.isAccessible = true
            if (f.type == Int::class.javaPrimitiveType) {
                f.setInt(null, 1)
                FkLogBridge.d("miui: sIsImeSupport = 1")
            }
        }.onFailure { FkLogBridge.e("miui: 写 sIsImeSupport 失败", it) }

        runCatching {
            val f = injector.getDeclaredField("sIsMiuiBottomSupport")
            f.isAccessible = true
            if (f.type == Boolean::class.javaPrimitiveType && !f.getBoolean(null)) {
                f.setBoolean(null, true)
            }
        }

        hookBoolean(iface, injector, "isImeSupport", "miui_isImeSupport", Context::class.java)
        hookBoolean(iface, injector, "isCanLoadPlugin", "miui_isCanLoadPlugin", Context::class.java)
        hookBoolean(iface, injector, "isCanShowMiuiBottom", "miui_isCanShowMiuiBottom")
    }

    private fun hookBoolean(
        iface: XposedInterface,
        cls: Class<*>,
        name: String,
        id: String,
        vararg params: Class<*>,
    ) {
        val m = runCatching { cls.getDeclaredMethod(name, *params) }.getOrNull() ?: run {
            FkLogBridge.d("miui: $name 不存在（跳过）")
            return
        }
        if (m.returnType != Boolean::class.javaPrimitiveType) return
        hook(iface, m, id) { chain ->
            val original = chain.proceed()
            if (enabledNow()) true else original
        }
    }

    // ------------------------------------------------- 2. 底栏视图挂上来了

    private fun hookBottomViewAdded(iface: XposedInterface, injector: Class<*>) {
        val method = injector.declaredMethods.firstOrNull { it.name == "addMiuiBottomView" }
        if (method == null) {
            FkLogBridge.e("miui: 找不到 addMiuiBottomView")
            return
        }
        FkLogBridge.d(
            "miui: addMiuiBottomView 签名 = " +
                method.parameterTypes.joinToString(",") { it.simpleName }
        )
        hook(iface, method, "miui_addBottomView") { chain ->
            val result = chain.proceed()
            runCatching { onBottomViewAdded(chain.getArgs()) }
                .onFailure { FkLogBridge.e("miui: 登记底栏失败", it) }
            result
        }
    }

    private fun onBottomViewAdded(args: List<Any?>) {
        if (!enabledNow()) return
        val views = args.mapNotNull { it as? View }
        if (views.isEmpty()) return

        // 关系优先：root 是「同时装着另外两个 ViewGroup」的那个容器，
        // 这样 HyperOS 4 的 6 参 / HyperOS 3 的 7 参都能认，不用写死下标。
        var root: View? = null
        var fullscreen: ViewGroup? = null
        var inputFrame: ViewGroup? = null
        var bottomArea: View? = null

        val groups = views.filterIsInstance<ViewGroup>()
        root = groups.firstOrNull { g ->
            views.count { it !== g && it.parent === g } >= 2
        }
        if (root != null) {
            val kids = views.filter { it !== root && it.parent === root }
            val kidGroups = kids.filterIsInstance<ViewGroup>()
            if (kidGroups.size >= 2) {
                fullscreen = kidGroups.firstOrNull { it.visibility != View.VISIBLE } ?: kidGroups[0]
                inputFrame = kidGroups.firstOrNull { it !== fullscreen }
            }
            bottomArea = kids.firstOrNull { it !is ViewGroup } ?: kids.lastOrNull { it !== inputFrame && it !== fullscreen }
        }

        // 关系认不出来时按签名兜底（6 参 = HyperOS 4，7 参 = HyperOS 3）
        if (root == null || inputFrame == null) {
            val g = views.filterIsInstance<ViewGroup>()
            if (g.size >= 2) {
                fullscreen = g[0]
                inputFrame = g[1]
            }
            root = views.firstOrNull { it is ViewGroup && it !== fullscreen && it !== inputFrame }
            bottomArea = views.lastOrNull { it !== root && it !== fullscreen && it !== inputFrame }
        }
        if (root == null || inputFrame == null) {
            FkLogBridge.e("miui: 认不出底栏三兄弟，params=" + views.joinToString { it.javaClass.simpleName })
            return
        }
        if (!dumpedTree) {
            dumpedTree = true
            dumpTree("addMiuiBottomView", root, fullscreen, inputFrame, bottomArea)
        }

        register(inputFrame, root, fullscreen, bottomArea)
        // 冷启动那几帧底栏还没量出尺寸，applyBarFrost 会在「bar.width <= 0」直接返回，
        // 之后补色轮询很快就收工，没人再补 —— 表现就是第一次唤起没磨砂。
        // 这里等它真正有尺寸了补一次上色+挂模糊
        bottomArea?.let { b ->
            b.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width <= 0 || v.height <= 0) {
                    return@addOnLayoutChangeListener
                }
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (nowMs - lastBarLayoutFix < 800L) {
                    return@addOnLayoutChangeListener
                }
                lastBarLayoutFix = nowMs
                v.post {
                    runCatching { paintBottomBar() }
                        .onFailure { FkLogBridge.e("miui: 底栏尺寸就绪补色失败", it) }
                }
            }
        }
        runCatching { paintBottomBar() }
            .onFailure { FkLogBridge.e("miui: 底栏上色失败", it) }
        // 皮肤是在底栏建好之后才贴上去的，这里逐帧盯一会儿，把默认亮灰立刻换掉
        val anchor = bottomArea ?: root
        var frames = 0
        var stable = 0
        val poll = object : Runnable {
            override fun run() {
                if (!enabledNow()) return
                val c = skinPanelColor()
                if (c != currentBarColor) {
                    runCatching { paintBottomBar(c) }
                        .onFailure { FkLogBridge.e("miui: 底栏补色失败", it) }
                    stable = 0
                } else {
                    runCatching { applyBarFrost(c) }
                    stable++
                }
                frames++
                // 皮肤贴上去要几百毫秒，前 30 帧不算「稳定」，之后连续 45 帧不变才收工
                val done = frames >= 300 || (frames > 30 && stable >= 90)
                if (!done) {
                    anchor.postOnAnimation(this)
                } else {
                    FkLogBridge.d("miui: 补色结束 frames=" + frames + " 末色=" + Integer.toHexString(currentBarColor))
                }
            }
        }
        anchor.postOnAnimation(poll)
        FkLogBridge.d(
            "miui: 底栏已登记 inputFrame=${inputFrame.javaClass.simpleName}" +
                " root=${root.javaClass.simpleName} bottom=${bottomArea?.javaClass?.simpleName}"
        )
    }

    private fun register(
        inputFrame: ViewGroup,
        root: View,
        fullscreen: ViewGroup?,
        bottomArea: View?,
    ) {
        if (fullscreen == null || bottomArea == null) return
        frames[inputFrame] = Triple(
            WeakReference(fullscreen),
            WeakReference(root),
            WeakReference(bottomArea)
        )
        decorToFrame[root.rootView] = WeakReference(inputFrame)
    }

    private fun dumpTree(tag: String, vararg views: View?) {
        views.filterNotNull().forEach { v ->
            val parent = v.parent
            val lp = v.layoutParams
            val weight = (lp as? LinearLayout.LayoutParams)?.weight ?: 0f
            FkLogBridge.d(
                "miui tree[$tag] ${v.javaClass.name} id=${v.id}" +
                    " vis=${v.visibility} size=${v.width}x${v.height}" +
                    " pad=${v.paddingBottom} lp=${lp?.javaClass?.simpleName}" +
                    " h=${lp?.height} w=$weight" +
                    " parent=${parent?.javaClass?.simpleName}" +
                    " kids=${(v as? ViewGroup)?.childCount ?: -1}"
            )
        }
    }

    // ------------------------------------------------- 3. bottom 插件 ClassLoader

    private fun hookLoadDex(iface: XposedInterface) {
        val loader = runCatching {
            Class.forName("android.inputmethodservice.InputMethodModuleManager", false, null)
        }.getOrNull() ?: run {
            FkLogBridge.d("miui: 无 InputMethodModuleManager")
            return
        }
        val m = loader.declaredMethods.firstOrNull {
            it.name == "loadDex" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == ClassLoader::class.java &&
                it.parameterTypes[1] == String::class.java
        } ?: run {
            FkLogBridge.d("miui: loadDex 签名不匹配")
            return
        }
        hook(iface, m, "miui_loadDex") { chain ->
            val arg0 = chain.getArg(0) as? ClassLoader
            val arg1 = chain.getArg(1) as? String
            val result = chain.proceed()
            runCatching {
                FkLogBridge.d("miui: loadDex path=$arg1 parent=${arg0?.javaClass?.simpleName}")
                // 先看小米自己把插件装进哪个 loader（sClassLoader），没有就自己补一个
                val fromInjector = injectorClass?.let { cls ->
                    runCatching {
                        val f = cls.getDeclaredField("sClassLoader")
                        f.isAccessible = true
                        f.get(null) as? ClassLoader
                    }.getOrNull()
                }
                val target = fromInjector ?: arg0
                if (target != null) installBottomManager(target)
                else FkLogBridge.e("miui: loadDex 后仍拿不到 ClassLoader")
            }.onFailure { FkLogBridge.e("miui: loadDex 处理失败", it) }
            result
        }
    }

    private fun installBottomManager(cl: ClassLoader) {
        if (bottomManagerHooked) return
        val cls = runCatching { Class.forName(BOTTOM_MANAGER, false, cl) }.getOrNull()
        if (cls == null) {
            FkLogBridge.e("miui: 在 ${cl.javaClass.simpleName} 里找不到 $BOTTOM_MANAGER")
            return
        }
        bottomManagerClass = cls
        bottomManagerHooked = true
        val iface = ifaceRef ?: return
        FkLogBridge.d("miui: 装载 ${BOTTOM_MANAGER} 成功，开始挂钩子")

        runCatching {
            val f = cls.getDeclaredField("sIsImeSupport")
            f.isAccessible = true
            if (f.type == Int::class.javaPrimitiveType) f.setInt(null, 1)
        }
        hookBoolean(iface, cls, "isXiaoAiEnable", "miui_isXiaoAiEnable")

        // 切换输入法的候选列表：直接给系统里已启用的全部输入法
        runCatching {
            val m = cls.getDeclaredMethod("getSupportIme")
            m.isAccessible = true
            iface.hook(m).setId("miui_getSupportIme").intercept { chain ->
                if (!enabledNow()) return@intercept chain.proceed()
                val helper = runCatching {
                    val f = cls.getDeclaredField("sBottomViewHelper")
                    f.isAccessible = true
                    f.get(null)
                }.getOrNull()
                val imm = helper?.let {
                    runCatching {
                        val f = it.javaClass.getDeclaredField("mImm")
                        f.isAccessible = true
                        f.get(it) as? InputMethodManager
                    }.getOrNull()
                }
                imm?.enabledInputMethodList ?: chain.proceed()
            }
        }.onFailure { FkLogBridge.d("miui: getSupportIme 跳过（${it.javaClass.simpleName}）") }

        cls.declaredMethods.firstOrNull { it.name == "addMiuiBottomView" }?.let { m ->
            hook(iface, m, "miui_addBottomView_bm") { chain ->
                val result = chain.proceed()
                runCatching { onBottomViewAdded(chain.getArgs()) }
                result
            }
        }

        runCatching {
            val f = cls.getDeclaredField("sClipboardWindow")
            f.isAccessible = true
            clipboardWindowField = f
            FkLogBridge.d("miui: 拿到 sClipboardWindow 字段")
        }.onFailure { FkLogBridge.d("miui: 没有 sClipboardWindow 字段") }

        runCatching {
            clipboardManagerField = cls.getDeclaredField("sMiuiClipboardManager").apply { isAccessible = true }
            FkLogBridge.d("miui: sMiuiClipboardManager = ${clipboardManagerField?.get(null)}")
        }

        // 诊断：看谁在给底栏上色（澎湃自己会按系统主题再刷一遍，可能盖掉我们的颜色）
        runCatching {
            val m = cls.declaredMethods.firstOrNull { it.name == "customizeBottomViewColor" }
                ?: return@runCatching
            hook(iface, m, "miui_cmv") { chain ->
                val a = chain.getArgs()
                val hex = a.drop(1).mapNotNull { it as? Int }
                    .joinToString(",") { Integer.toHexString(it) }
                FkLogBridge.d(
                    "miui: cmv(${a.firstOrNull()}) bg/icon=" + hex +
                        " caller=" + runCatching {
                            Throwable().stackTrace.drop(2).take(3)
                                .joinToString("<") { it.className.substringAfterLast('.') + "." + it.methodName }
                        }.getOrNull()
                )
                chain.proceed()
            }
        }.onFailure { FkLogBridge.e("miui: cmv 挂钩失败", it) }

        runCatching {
            val f = cls.getDeclaredField("sBottomViewHelper")
            f.isAccessible = true
            val helper = f.get(null) ?: return@runCatching
            val mf = helper.javaClass.getDeclaredField("mInputFrame")
            mf.isAccessible = true
            val frame = mf.get(helper) as? ViewGroup ?: return@runCatching
            val gf = helper.javaClass.getDeclaredField("mFullscreenArea")
            gf.isAccessible = true
            val full = gf.get(helper) as? ViewGroup ?: return@runCatching
            val rf = helper.javaClass.getDeclaredField("mRootView")
            rf.isAccessible = true
            val root = rf.get(helper) as? View ?: return@runCatching
            val bf = helper.javaClass.getDeclaredField("mMiuiBottomArea")
            bf.isAccessible = true
            val bottom = bf.get(helper) as? View ?: return@runCatching
            register(frame, root, full, bottom)
            FkLogBridge.d("miui: 从 sBottomViewHelper 直接登记成功")
        }
    }

    // ------------------------------------------------- 4. 生命周期 / 尺寸补偿

    private fun hookImeLifecycle(iface: XposedInterface) {
        runCatching {
            InputMethodService::class.java.declaredMethods
                .filter {
                    it.name in setOf("showWindow", "hideWindow", "doStartInput", "updateFullscreenMode")
                }
                .forEach { m ->
                    hook(iface, m, "miui_ims_${m.name}") { chain ->
                        runCatching {
                            val frame = readField(chain.getThisObject(), "mInputFrame") as? ViewGroup
                            if (frame != null) restore(frame)
                        }
                        chain.proceed()
                    }
                }
        }.onFailure { FkLogBridge.e("miui: IMS 生命周期钩子失败", it) }

        runCatching {
            val dispatch = Class.forName("android.view.ViewRootImpl")
                .getDeclaredMethod("dispatchApplyInsets", View::class.java)
            hook(iface, dispatch, "miuiDispatchInsets") { chain ->
                runCatching {
                    val decor = chain.getArg(0) as? View
                    val frame = decor?.let { decorToFrame[it]?.get() }
                    if (frame != null) restore(frame)
                }
                chain.proceed()
            }
        }.onFailure { FkLogBridge.d("miui: dispatchApplyInsets 跳过") }

        runCatching {
            val measure = Class.forName("com.android.internal.policy.DecorView")
                .getDeclaredMethod(
                    "onMeasure",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
                )
            // 在窗口量两个兄弟之前先归一化，避免出现一帧「键高没补」的跳动
            hook(iface, measure, "miuiDecorMeasure") { chain ->
                runCatching {
                    val decor = chain.getThisObject() as? View
                    val frame = decor?.let { decorToFrame[it]?.get() }
                    if (frame != null) reconcile(frame)
                }
                chain.proceed()
            }
        }.onFailure { FkLogBridge.d("miui: DecorView.onMeasure 跳过") }
    }

    private fun readField(obj: Any?, name: String): Any? = runCatching {
        var c: Class<*>? = obj?.javaClass
        while (c != null) {
            runCatching {
                val f = c!!.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            }
            c = c!!.superclass
        }
        null
    }.getOrNull()

    private fun reconcile(inputFrame: ViewGroup) {
        val triple = frames[inputFrame] ?: return
        val fullscreen = triple.first.get() ?: return
        val root = triple.second.get() ?: return
        val bottomArea = triple.third.get() ?: return

        val contentView = (0 until inputFrame.childCount)
            .map { inputFrame.getChildAt(it) }
            .firstOrNull { it.visibility == View.VISIBLE }
        val navigationInset = root.rootWindowInsets
            ?.getInsets(WindowInsets.Type.navigationBars())
            ?.bottom

        val adjusted = adjustedContent[inputFrame]?.get()
        if (adjusted != null && adjusted !== contentView) restore(inputFrame)

        val compensation = compensations.getOrPut(inputFrame) { Compensation() }
        val frameParams = inputFrame.layoutParams as? LinearLayout.LayoutParams
        val update = compensation.reconcile(
            eligible = contentView != null && eligible(root, fullscreen, inputFrame, contentView, bottomArea),
            navigationInset = navigationInset,
            paddingBottom = contentView?.paddingBottom,
            spacer = spacerOf(fullscreen),
            useFlexibleSpacer = frameParams?.height == ViewGroup.LayoutParams.WRAP_CONTENT &&
                frameParams.weight == 0f
        )
        apply(update, contentView, fullscreen)
        if (compensation.hasAdjustedPadding && contentView != null) {
            adjustedContent[inputFrame] = WeakReference(contentView)
        } else {
            adjustedContent.remove(inputFrame)
        }
        runCatching { syncClipboardColor() }
        runCatching { scanClipboardViews(root) }
    }

    private val loggedClipboardViews = HashSet<String>()

    /** 诊断：键盘窗口里到底谁是「澎湃剪切板」，把类名/背景色记下来 */
    private fun scanClipboardViews(root: View) {
        val decor = root.rootView
        fun walk(v: View, depth: Int) {
            if (depth > 20) return
            val name = v.javaClass.name
            if (name.contains("clipboard", true) || name.contains("Clipboard", true)) {
                val key = name + "#" + v.id
                val bg = v.background
                val color = bg?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
                if (loggedClipboardViews.add(key + "_" + v.visibility)) {
                    FkLogBridge.d(
                        "miui: 剪切板视图 $name id=${v.id} vis=${v.visibility}" +
                            " bg=${bg?.javaClass?.name} color=${color?.let { Integer.toHexString(it) }}" +
                            " size=${v.width}x${v.height}"
                    )
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(decor, 0)
        dumpClipboardManager()
        dumpClipboardTreeWhenOpen(decor)
    }

    /** 诊断：剪切板被选中时，把键盘窗口的视图树（含背景色）打一次 */
    private fun dumpClipboardTreeWhenOpen(decor: View) {
        if (clipboardTreeDumped) return
        val open = runCatching {
            val f = bottomManagerClass?.getDeclaredField("sIsClipboardFunctionSelected")
                ?.apply { isAccessible = true }
            f?.getBoolean(null) == true
        }.getOrDefault(false)
        if (!open) return
        clipboardTreeDumped = true
        FkLogBridge.d("miui: === 剪切板打开，视图树开始 ===")
        fun walk(v: View, depth: Int) {
            if (depth > 30) return
            val bg = v.background
            val color = bg?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
            FkLogBridge.d(
                "miui: T$depth ${v.javaClass.simpleName} id=${v.id} vis=${v.visibility}" +
                    " bg=${bg?.javaClass?.simpleName} c=${color?.let { Integer.toHexString(it) }}" +
                    " r=${v.left},${v.top},${v.right},${v.bottom}"
            )
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(decor, 0)
        FkLogBridge.d("miui: === 剪切板视图树结束 ===")
    }

    private var cmDumped = false

    /** 诊断：剪切板管理器是懒创建的，等它出现再把结构打出来 */
    private fun dumpClipboardManager() {
        if (cmDumped) return
        val cm = runCatching { clipboardManagerField?.get(null) }.getOrNull() ?: return
        cmDumped = true
        val c = cm.javaClass
        FkLogBridge.d("miui: CM 类 ${c.name} 父类 ${c.superclass?.name}")
        c.declaredFields.forEach {
            val v = runCatching { it.isAccessible = true; it.get(cm) }.getOrNull()
            FkLogBridge.d("miui: CM field ${it.type.simpleName} ${it.name} = ${v?.javaClass?.name}")
        }
        c.declaredMethods.forEach {
            FkLogBridge.d("miui: CM method ${it.name}${it.parameterTypes.joinToString(",", "(", ")") { p -> p.simpleName }}")
        }
    }

    private fun spacerOf(fullscreen: ViewGroup?): SpacerLayout? =
        (fullscreen?.layoutParams as? LinearLayout.LayoutParams)?.let {
            SpacerLayout(it.height, it.weight)
        }

    private fun apply(update: Update, contentView: View?, fullscreen: ViewGroup?) {
        update.paddingBottom?.let { pad ->
            if (contentView != null && contentView.paddingBottom != pad) {
                contentView.setPadding(
                    contentView.paddingLeft, contentView.paddingTop,
                    contentView.paddingRight, pad
                )
            }
        }
        update.spacer?.let { layout ->
            val params = fullscreen?.layoutParams as? LinearLayout.LayoutParams ?: return@let
            if (params.height != layout.height || params.weight != layout.weight) {
                params.height = layout.height
                params.weight = layout.weight
                fullscreen.layoutParams = params
            }
        }
    }

    private fun restore(inputFrame: ViewGroup) {
        val contentView = adjustedContent.remove(inputFrame)?.get()
        val fullscreen = frames[inputFrame]?.first?.get()
        val update = compensations[inputFrame]?.release(contentView?.paddingBottom, spacerOf(fullscreen))
            ?: return
        apply(update, contentView, fullscreen)
    }

    private fun eligible(
        rootView: View,
        fullscreenArea: ViewGroup,
        inputFrame: ViewGroup,
        contentView: View,
        bottomArea: View,
    ): Boolean {
        // 用布局契约判断，不看上一帧的坐标/高度
        if (rootView !is LinearLayout || rootView.orientation != LinearLayout.VERTICAL) return false
        if (fullscreenArea.parent !== rootView || inputFrame.parent !== rootView) return false
        if (bottomArea.parent !== rootView) return false
        if (fullscreenArea.visibility == View.VISIBLE) return false
        if (inputFrame.visibility != View.VISIBLE) return false
        if (bottomArea.visibility != View.VISIBLE) return false
        if (fullscreenArea.layoutParams !is LinearLayout.LayoutParams) return false
        if (inputFrame.paddingBottom != 0) return false

        val frameParams = inputFrame.layoutParams as? LinearLayout.LayoutParams ?: return false
        val contentParams = contentView.layoutParams as? FrameLayout.LayoutParams ?: return false
        val bottomParams = bottomArea.layoutParams as? LinearLayout.LayoutParams ?: return false
        val verticalGravity = contentParams.gravity and Gravity.VERTICAL_GRAVITY_MASK
        val wrapsContent = frameParams.height == ViewGroup.LayoutParams.WRAP_CONTENT &&
            frameParams.weight == 0f
        val fills = (frameParams.height == 0 && frameParams.weight > 0f) ||
            (frameParams.height == ViewGroup.LayoutParams.MATCH_PARENT && frameParams.weight == 0f)
        return (wrapsContent || fills) &&
            (contentParams.height == ViewGroup.LayoutParams.WRAP_CONTENT ||
                contentParams.height == ViewGroup.LayoutParams.MATCH_PARENT) &&
            contentParams.topMargin == 0 && contentParams.bottomMargin == 0 &&
            (contentParams.gravity == -1 || verticalGravity == Gravity.TOP || verticalGravity == 0) &&
            bottomParams.height != 0 && bottomParams.weight == 0f
    }

    // ------------------------------------------------- 5. 颜色

    private fun paintBottomBar(colorOverride: Int? = null) {
        val injector = injectorClass ?: return
        if (!enabledNow()) return
        val m = injector.getDeclaredMethod(
            "customizeBottomViewColor",
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        m.isAccessible = true
        val bg = colorOverride ?: skinPanelColor()
        val content = if (luminance(bg) > 0.55) 0xFF202020.toInt() else 0xFFF5F5F5.toInt()
        // 喂给 MIUI 的底色也要带 alpha：底栏那层是它自己画的，
        // 给它不透明色就成了一整条实色，磨砂和半透全被盖掉
        val bgArg = if (HostConfig.frostedEnabled()) translucentPanel(bg) else bg
        m.invoke(null, true, bgArg, content, content)
        currentBarColor = bg
        // 皮肤重刷 / 换主题都会重新上色，这里把挂模糊的次数放回去，
        // 否则前 3 次挂完就再也补不上了
        barBlurTries = 0
        applyBarFrost(bg)
        FkLogBridge.d(
            "miui: 底栏上色 bg=" + Integer.toHexString(bg) +
                " content=" + Integer.toHexString(content) +
                " override=" + (colorOverride != null)
        )
    }

    private var barBlurTarget: java.lang.ref.WeakReference<View>? = null
    private var barBlurTries = 0
    private var barFrozen = false
    private var motionWatched = false
    private val winHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val thawTask = Runnable { if (barFrozen) thawBar() }
    private var lastWinSig = 0
    private var winStillSince = 0L
    private var barBlurAt = 0L
    private var blurRadiusProbeLogged = false
    private var barDumped = false

    /** 一次性把底栏子树打出来：到底哪一层在画不透明底 */
    private fun dumpBarTree(v: View, depth: Int) {
        val bg = v.background
        val c = bg?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
        FkLogBridge.d(
            "miui bar[" + depth + "] " + v.javaClass.simpleName +
                " id=" + v.id + " bg=" + bg?.javaClass?.simpleName +
                " color=" + (c?.let { Integer.toHexString(it) } ?: "-") +
                " size=" + v.width + "x" + v.height + " vis=" + v.visibility
        )
        if (v is ViewGroup && depth < 4) {
            for (i in 0 until v.childCount) dumpBarTree(v.getChildAt(i), depth + 1)
        }
    }

    private var frostGateLogged = false

    private fun applyBarFrost(barColor: Int) {
        val fr = HostConfig.frostedEnabled()
        val hyper = HostConfig.isHyperOs()
        if (!frostGateLogged) {
            frostGateLogged = true
            FkLogBridge.d("miui: 磨砂门禁 frosted=" + fr + " hyper=" + hyper + " bar=" + (bottomAreaNow() != null))
        }
        if (!fr || !hyper) return
        val bar = bottomAreaNow() ?: return
        if (!motionWatched) watchWindowMotion(bar.rootView)
        if (!barDumped) {
            barDumped = true
            dumpBarTree(bar, 0)
        }
        val want = translucentPanel(barColor)
        // 真正画不透明底的是底栏里那层 RelativeLayout，不是外层容器；
        // 后序遍历，把所有实色底都换成半透，最后命中的那层最深，拿它挂模糊
        var painted: View? = null
        fun walk(v: View) {
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            // 底栏左右那两个按钮的图标就画在 ImageView 的 background 上，
            // 换成纯色立刻变成白方块，图标直接消失，所以这类一律不碰
            if (v is android.widget.ImageView) return
            val bg = v.background ?: return
            val c = runCatching { colorOfDrawable(bg) }.getOrNull()
            // 读得出色就按 alpha 判（高亮条 0x33 那种要留），读不出色的实心背景也一并半透化
            if (c != null && Color.alpha(c) <= 200) return
            // 只换铺满整条底栏的那层；图标的小圆底是圆形 drawable，拍成纯色就成方块了
            if (bar.width <= 0 || v.width < bar.width * 0.8f) return
            v.background = android.graphics.drawable.ColorDrawable(want)
            painted = v
        }
        walk(bar)
        val target = painted ?: bar
        // 底栏在 addMiuiBottomView 那一刻还没 attach（vri=null），模糊挂不上，
        // 等它真正上屏、有尺寸之后再补，挂几次就收手
        if (!target.isAttachedToWindow || target.width == 0) return
        // 反复重挂会把宿主窗口的 peekThrough 链打断，整屏变黑（已实测），
        // 所以不能每帧挂。getMiBackgroundBlurRadius 这个探针在本机恒返回 0、
        // 没法用来判断“模糊还在不在”，所以回到「同一层最多挂 3 次」：
        // 这 3 次机会在底栏重新上色（皮肤重刷）时会重新给，够覆盖重建场景
        if (barBlurTarget?.get() === target && barBlurTries >= 3) return
        if (barBlurTarget?.get() !== target) barBlurTries = 0
        barBlurTarget = java.lang.ref.WeakReference(target)
        barBlurTries++
        val d = target.resources.displayMetrics.density
        Entry.applyPopupBlur(target, Entry.blurRadiusDpNow().toFloat() * d)
        FkLogBridge.d(
            "miui: 底栏磨砂 bg=" + Integer.toHexString(want) +
                " layer=" + target.javaClass.simpleName +
                " blurDp=" + Entry.blurRadiusDpNow() + " try=" + barBlurTries +
                " size=" + target.width + "x" + target.height
        )
    }

    /**
     * 窗口一动（切换应用的上滑手势、窗口缩放），MIUI 的实时模糊每帧都要重新采样，
     * 亮色模式下那 10% 透光看着就是在“闪”。这里在窗口移动期间把底栏冻结成不透明实色、
     * 同时关掉模糊；窗口停稳 260ms 后再挂回磨砂。
     */
    private fun watchWindowMotion(decor: View?) {
        if (motionWatched || decor == null) return
        motionWatched = true
        decor.viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                private val loc = IntArray(2)
                override fun onPreDraw(): Boolean {
                    runCatching {
                        decor.getLocationOnScreen(loc)
                        val sig = ((loc[0] * 31 + loc[1]) * 31 + decor.height) * 31 + decor.width
                        val now = android.os.SystemClock.uptimeMillis()
                        if (sig != lastWinSig) {
                            lastWinSig = sig
                            winStillSince = now
                            freezeBar()
                            // 解冻不能只靠 onPreDraw 再来一帧：窗口停住后就不再重绘了，
                            // preDraw 不跑就永远卡在“冻结”状态，磨砂再也回不来
                            winHandler.removeCallbacks(thawTask)
                            winHandler.postDelayed(thawTask, 320L)
                        }
                    }
                    return true
                }
            })
    }

    /** 冻结：底栏换成不透明实色，并关掉模糊 */
    private fun freezeBar() {
        val t = barBlurTarget?.get() ?: return
        if (!enabledNow()) return
        barFrozen = true
        t.background = android.graphics.drawable.ColorDrawable(
            0xFF000000.toInt() or (currentBarColor and 0x00FFFFFF))
        Entry.clearBarBlur(t)
    }

    /** 解冻：恢复半透，重新挂磨砂 */
    private fun thawBar() {
        val t = barBlurTarget?.get()
        barFrozen = false
        if (t == null || !enabledNow()) return
        t.background = android.graphics.drawable.ColorDrawable(translucentPanel(currentBarColor))
        barBlurTries = 0
        val d = t.resources.displayMetrics.density
        Entry.applyPopupBlur(t, Entry.blurRadiusDpNow().toFloat() * d)
    }

    // ------------------------------------------- 剪切板弹出时跟它同一个色

    /** 底栏和澎湃剪切板是两块，剪切板用的是自己的材质色，底栏不跟着改就会有一条色差 */
    private fun syncClipboardColor() {
        val field = clipboardWindowField ?: return
        val popup = runCatching { field.get(null) as? PopupWindow }.getOrNull() ?: return
        if (!popup.javaClass.name.contains("Clipboard", true)) return
        val showing = popup.isShowing
        if (showing == clipboardWasShowing) return
        clipboardWasShowing = showing
        if (!showing) {
            FkLogBridge.d("miui: 剪切板关闭 -> 底栏恢复面板色")
            paintBottomBar()
            return
        }
        // 底栏是输入法自己的皮肤区域，剪切板弹出时保持皮肤色，不再跟着染蓝
        FkLogBridge.d("miui: 剪切板打开 -> 底栏保持皮肤色")
    }

    private fun sampleClipboardColor(popup: PopupWindow): Int? {
        val content = popup.contentView ?: return null
        var found: Int? = null
        fun walk(v: View, depth: Int) {
            if (found != null || depth > 12) return
            val bg = v.background
            val c = bg?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
            if (c != null && Color.alpha(c) > 0) {
                FkLogBridge.d(
                    "miui: 剪切板取色 ${v.javaClass.simpleName} / ${bg?.javaClass?.simpleName}" +
                        " -> " + Integer.toHexString(c) + " alpha=" + Color.alpha(c) +
                        " size=${v.width}x${v.height}"
                )
                found = c
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(content, 0)
        val c = found ?: return null
        return if (Color.alpha(c) == 255) c
        else (c and 0x00FFFFFF) or (maxOf(Color.alpha(c), 0xE6) shl 24)
    }

    private fun colorOfDrawable(d: android.graphics.drawable.Drawable): Int? = when (d) {
        is android.graphics.drawable.ColorDrawable -> d.color
        is android.graphics.drawable.GradientDrawable -> d.color?.defaultColor
        else -> null
    }

    /** 直接从键盘窗口上取当前皮肤的面板色（深色皮肤就是深色），比读配置文件可靠 */
    private fun windowPanelColor(): Int? {
        val candidates = ArrayList<View>()
        frames.values.forEach { t ->
            t.third.get()?.let { candidates.add(it) }
            t.second.get()?.let { candidates.add(it) }
        }
        adjustedContent.values.forEach { it.get()?.let { v -> candidates.add(v) } }
        for (v in candidates) {
            // 模块自己的面板：TopRoundDrawable -> PanelLayer -> 实色层
            val tr = v.background as? TopRoundDrawable
            val inner = tr?.inner
            if (inner is Entry.PanelLayer) {
                for (i in 0 until inner.numberOfLayers) {
                    val l = runCatching { inner.getDrawable(i) }.getOrNull()
                    if (l is android.graphics.drawable.ColorDrawable) {
                        val c = l.color
                        if (Color.alpha(c) == 0xFF) return c
                    }
                }
            }
            // 只认模块自己贴上去的面板层；宿主垫底的 e2e2e2 之类不能当皮肤色，
            // 否则深色皮肤会被判成亮色，整条暗色链路（暗色重绘 / 磨砂 / 半透）全部走错分支
            continue
        }
        return null
    }

    /** 剪切板面板色：深色皮肤统一压到 #121212，亮色皮肤还是跟键盘面板一致 */
    private fun clipboardPanelColor(): Int {
        // 剪切板面板直接用输入法当前皮肤的面板色：亮色模式就是亮色底、暗色模式就是暗色底，
        // 不透明。跟键盘面板同色，两块才是同一种材质
        return skinPanelColor()
    }

    /** 面板色按皮肤原始 alpha 做半透（磨砂才用；关磨砂时仍是不透明） */
    private fun translucentPanel(opaque: Int): Int {
        val a = Entry.panelAlphaNow()
        val alpha = if (a in 8..250) a else 0xE6
        return (alpha shl 24) or (opaque and 0x00FFFFFF)
    }

    /** 当前皮肤的真实面板色：先看窗口上真贴的那层色，再问模块字段，最后退回配置文件 */
    private fun skinPanelColor(): Int {
        // 顺序很重要：模块自己按当前亮/暗/极暗段解析出来的 panelColor 才是真值。
        // 宿主窗口上那层在刚唤起的前几帧还是 MIUI 的默认亮灰，
        // 以前优先信它，底栏就被定格成亮灰，跟深色的键盘面板色差一眼可见
        val own = Entry.panelColorNow()
        if (own != 0 && luminance(own) < 0.98) {
            return 0xFF000000.toInt() or (own and 0x00FFFFFF)
        }
        val applied = Entry.appliedPanelColorNow()
        if (Color.alpha(applied) == 0xFF && luminance(applied) < 0.98) {
            return 0xFF000000.toInt() or (applied and 0x00FFFFFF)
        }
        windowPanelColor()?.let { if (luminance(it) < 0.98) return it }
        return opaquePanelColor()
    }

    /** 当前皮肤的面板圆角（px） */
    private fun skinPanelRadiusPx(): Float {
        val dp = Entry.panelRadiusDpNow()
        if (dp <= 0) return 0f
        val density = bottomAreaNow()?.context?.resources?.displayMetrics?.density ?: 3f
        return dp * density
    }

    /** 从键盘面板的背景 drawable 上取圆角，剪切板跟着它走 */
    private fun windowPanelRadius(): Float? {
        val candidates = ArrayList<View>()
        frames.values.forEach { t ->
            t.third.get()?.let { candidates.add(it) }
            t.second.get()?.let { candidates.add(it) }
        }
        adjustedContent.values.forEach { it.get()?.let { v -> candidates.add(v) } }
        for (v in candidates) {
            val bg = v.background as? android.graphics.drawable.GradientDrawable ?: continue
            val r = bg.cornerRadius
            if (r > 0f) return r
        }
        return null
    }

    private fun opaquePanelColor(): Int {
        val raw = runCatching {
            val f = java.io.File(LIVE_FILE)
            if (!f.isFile) return@runCatching null
            val json = org.json.JSONObject(f.readText())
            val hex = json.optString("panelColor", "")
            if (hex.isBlank()) null
            else (java.lang.Long.parseLong(hex.removePrefix("#"), 16) and 0xFFFFFFFFL).toInt()
        }.getOrNull() ?: FALLBACK_PANEL
        return 0xFF000000.toInt() or (raw and 0x00FFFFFF)
    }

    private fun luminance(color: Int): Double {
        val r = Color.red(color) / 255.0
        val g = Color.green(color) / 255.0
        val b = Color.blue(color) / 255.0
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    // ------------------------------------------------- 6. 输入法列表

    private fun hookDeleteNotSupport(iface: XposedInterface, injector: Class<*>) {
        // 新版把监听器挪到了动态插件里，这边找不到就交给 bottom manager 那边
        listOf(injector).forEach { cls ->
            runCatching {
                val m = cls.declaredMethods.firstOrNull {
                    it.name == "deleteNotSupportIme" && it.parameterTypes.isEmpty()
                } ?: return@runCatching
                hook(iface, m, "miui_deleteNotSupport") { chain ->
                    if (enabledNow()) null else chain.proceed()
                }
            }
        }
    }

    /** 抓澎湃剪切板自己的展开/收起动画时长和插值器，底栏照着它来 */
    private fun installAnimatorProbe(iface: XposedInterface) {
        if (animatorHooked) return
        animatorHooked = true
        runCatching {
            val cls = android.animation.ValueAnimator::class.java
            val m = cls.getDeclaredMethod("start")
            hook(iface, m, "miui_animator_probe") { chain ->
                val r = chain.proceed()
                val a = chain.thisObject as? ValueAnimator
                val now = android.os.SystemClock.uptimeMillis()
                if (a != null && now - clipboardShowAt < 200 && clipboardShowAt > 0) {
                    val dur = a.duration
                    FkLogBridge.d(
                        "miui: 剪切板动画 ${a.javaClass.name} duration=$dur" +
                            " interp=${a.interpolator?.javaClass?.name}" +
                            " values=${runCatching { a.values?.joinToString() }.getOrNull()}"
                    )
                    if (dur in 60..1200) {
                        miuiClipAnimMs = dur
                        miuiClipInterpolator = a.interpolator
                    }
                }
                r
            }
        }.onFailure { FkLogBridge.e("miui: 动画探针安装失败", it) }
    }

    // ------------------------------------- 6.5 剪切板 popup（澎湃剪切板是独立窗口）

    private fun installPopupHooks(iface: XposedInterface) {
        if (popupHooksInstalled) return
        popupHooksInstalled = true
        val cls = PopupWindow::class.java
        cls.declaredMethods.forEach { m ->
            when (m.name) {
                "showAtLocation", "showAsDropDown" ->
                    hook(iface, m, "miui_popup_${m.name}${m.parameterCount}") { chain ->
                        val r = chain.proceed()
                        val self = chain.thisObject as? PopupWindow
                        if (self != null && self.javaClass.name.contains("Clipboard", true)) {
                            onClipboardShown(self)
                        }
                        r
                    }
                "dismiss" -> hook(iface, m, "miui_popup_dismiss") { chain ->
                    val self = chain.thisObject as? PopupWindow
                    val isClipboard = self != null && self.javaClass.name.contains("Clipboard", true)
                    val r = chain.proceed()
                    if (isClipboard) {
                        FkLogBridge.d("miui: 剪切板 popup 收起 -> 底栏恢复面板色")
                        removeTabGuard()
                        clipboardWasShowing = false
                        paintBottomBar()
                    }
                    r
                }
            }
        }
    }

    /**
     * logo 在资源加载这一层就换成我们的两色调版本。
     * 之前是等面板刷新时再去替换 ImageView 的 drawable，那时绿图已经画过一帧了；
     * 从 loadDrawable 这里换，绿图根本没有机会上屏。
     */
    private fun hookLogoResource(iface: XposedInterface) {
        if (logoResHooked) return
        logoResHooked = true
        runCatching {
            val cache = HashMap<Int, Boolean>()
            var n = 0
            android.content.res.Resources::class.java.declaredMethods
                .filter { it.name.contains("loadDrawable") }
                .forEach { m ->
                    val idx = m.parameterTypes.indexOfFirst { it == Int::class.javaPrimitiveType }
                    if (idx < 0) return@forEach
                    runCatching {
                        hook(iface, m, "miui_logo_res_" + m.parameterCount + "_" + idx) { chain ->
                            val r = chain.proceed()
                            val res = chain.getThisObject() as? android.content.res.Resources
                            val id = (chain.getArg(idx) as? Number)?.toInt()
                            if (r is Drawable && res != null && id != null &&
                                isLogoRes(res, id, cache)
                            ) {
                                Entry.wrapLogoDrawable(res, r)
                            } else r
                        }
                        n++
                    }
                }
            FkLogBridge.d("miui: logo 资源钩子安装完成 n=" + n)
        }.onFailure { FkLogBridge.e("miui: logo 资源钩子失败", it) }
    }

    private fun isLogoRes(
        res: android.content.res.Resources,
        id: Int,
        cache: HashMap<Int, Boolean>
    ): Boolean = cache.getOrPut(id) {
        runCatching {
            val name = res.getResourceName(id)
            name.endsWith("/icon_logo_grey") || name.endsWith("/icon_logo_grey_dark")
        }.getOrDefault(false)
    }

    private fun onClipboardShown(popup: PopupWindow) {
        clipboardShowAt = android.os.SystemClock.uptimeMillis()
        runCatching { recolorClipboard(popup) }
        // 底栏是输入法自己的皮肤区域，剪切板弹出时保持它原本的皮肤深灰，不再跟着染蓝
        clipboardWasShowing = true
    }

    /** 把澎湃剪切板面板改成跟输入法皮肤一致（深色皮肤时面板也是深色） */
    private fun recolorClipboard(popup: PopupWindow) {
        val cv = popup.contentView ?: return
        val panel = clipboardPanelColor()
        val dark = luminance(panel) < 0.55
        val card = findClipboardCard(cv)
        if (card == null) {
            FkLogBridge.d("miui: 剪切板卡片没找到，跳过染色")
            return
        }
        // 圆角外侧那圈是 outside_view 自己的背景（阴影/实色），会把圆角缺口填成一块方色，
        // 去掉它，圆角外面直接看到键盘面板
        findByName(cv, "outside_view")?.let { out ->
            if (out !== card) {
                val ob = out.background
                val oc = ob?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
                // 用透明 Drawable 而不是 null：PopupWindow 靠「背景非空」判定点外部可关
                out.background = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                FkLogBridge.d(
                    "miui: 剪切板外层透明 bg=" + (ob?.javaClass?.simpleName ?: "-") +
                        " color=" + (oc?.let { Integer.toHexString(it) } ?: "-") +
                        " pad=" + out.paddingLeft + "," + out.paddingTop
                )
            }
        }
        // 圆角外侧那圈黑是弹层某一层父容器画的方块底：从卡片一路往上清到窗口根
        run {
            var p: View? = cv
            var last: View? = null
            var guard = 0
            while (p != null && guard++ < 10) {
                if (p !== card) {
                    val b = p.background
                    p.background = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                    FkLogBridge.d(
                        "miui: 弹层父层透明 " + p.javaClass.simpleName +
                            " id=" + p.id + " bg=" + (b?.javaClass?.simpleName ?: "-") +
                            " color=" + (b?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
                            ?.let { Integer.toHexString(it) } ?: "-") +
                            " size=" + p.width + "x" + p.height
                    )
                }
                last = p
                p = p.parent as? View
            }
            // 诊断：把最外层（窗口根）也刷成蓝，看弹层窗口到底有多高、够不够盖住底栏
            last?.let { top ->
                FkLogBridge.d("miui: 弹层窗口根 " + top.javaClass.simpleName +
                    " size=" + top.width + "x" + top.height)
            }
        }
        val old = card.background
        val ownRadius = (old as? android.graphics.drawable.GradientDrawable)?.cornerRadius ?: 0f
        // 圆角跟输入法面板一致：自带圆角就用自带的，否则拷键盘面板的圆角
        val radius = if (ownRadius > 0f) ownRadius
        else (skinPanelRadiusPx().takeIf { it > 0f } ?: windowPanelRadius() ?: 0f)
        // 面板是磨砂半透的，剪切板也跟着半透 + 同一套 View 级模糊，不然两块面板一眼分家
        // 只在小工具上做：ColorOS 那边还没有给弹层套模糊，先保持实心，别透出按键
        val frosted = FROST_CLIPBOARD && HostConfig.frostedEnabled() && HostConfig.isHyperOs()
        // 面板半透时，上半截压在键盘面板上、底栏压在页面内容上，两块蓝必然不一样。
        // 要让面板和底栏看不出接缝，两边只能用同一个不透明色
        // 跟键盘面板完全同色，不透明（用户要求 100%）
        val cardColor = 0xFF000000.toInt() or (panel and 0x00FFFFFF)
        // 和键盘面板同一套绘制：SquirclePath 平滑圆角 + 同参数顶部高光，
        // 否则普通 GradientDrawable 的圆角会比面板"小一圈"，高光也接不上
        val tint = clipboardTint(cardColor)
        val glow = Entry.newTopGlow(radius)
        val layers = if (glow != null) arrayOf<android.graphics.drawable.Drawable>(tint, glow)
        else arrayOf<android.graphics.drawable.Drawable>(tint)
        card.background = TopRoundDrawable(Entry.PanelLayer(layers, null), radius, false)
        // 面板要一直盖到底栏：把高度撑到整个弹窗窗口的高度
        runCatching {
            val rootV = cv.rootView
            if (rootV != null && rootV.height > 0 && card.height != rootV.height) {
                val lp = card.layoutParams
                if (lp != null) {
                    lp.height = rootV.height
                    card.layoutParams = lp
                }
            }
        }
        card.clipToOutline = false
        // 剪切板弹层在独立的 popup 子窗口里，跨窗口模糊采样不到下层内容时 MIUI 会铺黑底，
        // 所以这一层不挂 View 级模糊。键盘面板和底栏的磨砂不经过这里，不受影响
        if (false && frosted) {
            val d = card.resources.displayMetrics.density
            Entry.applyPopupBlur(card, Entry.blurRadiusDpNow().toFloat() * d)
        }
        // 四角外那块黑色是 popup 自己的 window background（不在 View 树里，清 View 背景没用）。
        // 走官方入口把它换成一个同圆角的包装：底下接底栏，所以也只圆上面两角
        runCatching {
            val oldBg = popup.background
            if (radius > 1f && oldBg !is TopRoundDrawable) {
                val inner = oldBg ?: android.graphics.drawable.ColorDrawable(0xFF000000.toInt())
                popup.setBackgroundDrawable(TopRoundDrawable(inner, radius, false))
                FkLogBridge.d(
                    "miui: 弹层窗口底加圆角 原bg=" + (oldBg?.javaClass?.simpleName ?: "-") +
                        " r=" + radius
                )
            } else {
                FkLogBridge.d(
                    "miui: 弹层窗口底跳过 bg=" + (oldBg?.javaClass?.simpleName ?: "-") +
                        " r=" + radius
                )
            }
        }.onFailure { FkLogBridge.e("miui: 弹层窗口底加圆角失败", it) }
        // 四角那块黑是 com.miui.phrase 的 popup 窗口根（PopupDecorView）自己画的底，
        // 不在 inside_view 里，清 View 背景也会被它刷回来：给它套同圆角 + 每帧复位
        runCatching {
            val rootV = cv.rootView
            if (rootV != null && rootV !== card) {
                applyClipboardRoot(rootV, radius)
                FkLogBridge.d("miui: 窗口根圆角 " + rootV.javaClass.simpleName +
                    " r=" + radius + " size=" + rootV.width + "x" + rootV.height)
            }
        }.onFailure { FkLogBridge.e("miui: 窗口根圆角失败", it) }
        // 注意：这里以前有一行把输入法窗口 DecorView 的背景 setBackground(null)，
        // 是当初查「四角黑」时涂绿实验的残留。它会把 MIUI 给输入法窗口的那层底清掉，
        // 窗口仍带着 blur 请求却采样不到内容，结果整个 IME 窗口（键盘面板上方那片）
        // 直接画成黑的，且一直持续到进程重启。不要再加回来。
        guardClipboardCard(card, radius, cardColor, glow)
        tabDarkMode = dark
        registerClipboardTabs(cv)
        if (tabGuard == null) installTabGuard(cv)
        if (dark) restyleClipboardForDark(cv, card, panel)
        if (!clipboardDetailDumped) {
            clipboardDetailDumped = true
            // 从窗口根开始、等布局完成再 dump，才能看到真正铺满那块深色的是谁
            val root = cv.rootView ?: cv
            cv.post { runCatching { dumpClipboardDetail(root, 0) } }
        }
        FkLogBridge.d(
            "miui: 剪切板染色 panel=" + Integer.toHexString(panel) +
                " card=" + Integer.toHexString(cardColor) +
                " frosted=" + frosted + " blurDp=" + Entry.blurRadiusDpNow() +
                " dark=" + dark + " r=" + radius + " 卡片=" + card.javaClass.simpleName
        )
    }

    private val clipRootGuarded = java.util.WeakHashMap<View, IntArray>()

    /** 窗口根那层黑底：换成同圆角的，并每帧兜住 MIUI 的复位 */
    private fun applyClipboardRoot(root: View, radius: Float) {
        if (radius <= 1f) return
        fun paint() {
            val bg = root.background
            if (bg !is TopRoundDrawable) {
                // 窗口根这层彻底透明（绿色已改回 0），圆角仍保留，
                // 免得哪天 MIUI 又把底画回来时是一块方的
                root.background = TopRoundDrawable(
                    android.graphics.drawable.ColorDrawable(0x00000000), radius, false)
            }
        }
        paint()
        if (clipRootGuarded.containsKey(root)) return
        clipRootGuarded[root] = intArrayOf(0)
        root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val n = clipRootGuarded[root] ?: return true
                if (n[0] > 200) return true
                if (root.background !is TopRoundDrawable) {
                    n[0]++
                    paint()
                }
                return true
            }
        })
    }

    private val clipGuarded = java.util.WeakHashMap<View, IntArray>()

    /**
     * 剪切板面板的底色：整块统一用传入色（70% 蓝），不做渐变。
     */
    private fun clipboardTint(color: Int): android.graphics.drawable.Drawable =
        android.graphics.drawable.ColorDrawable(color)

    /**
     * 澎湃弹层每次 layout 都会把 inside_view 的背景刷回它自己的深色块，
     * 刷回来就又是一块直角实心；这里在每帧绘制前复位成我们的材质。
     */
    private fun guardClipboardCard(card: View, radius: Float, cardColor: Int, glow: android.graphics.drawable.Drawable?) {
        if (clipGuarded.containsKey(card)) return
        val counter = intArrayOf(0)
        clipGuarded[card] = counter
        card.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (counter[0] > 200) return true
                // 高度也要每帧兜一次：第一次拿到窗口根高度时往往是 0，
                // 撑不上去蓝色就盖不住底栏（只在底栏上另画一层蓝是另一回事）
                runCatching {
                    val rv = card.rootView
                    if (rv != null && rv.height > 0 && card.height != rv.height) {
                        val lp = card.layoutParams
                        if (lp != null) {
                            lp.height = rv.height
                            card.layoutParams = lp
                        }
                    }
                }
                if (card.background !is TopRoundDrawable) {
                    counter[0]++
                    val layers = if (glow != null) arrayOf<android.graphics.drawable.Drawable>(
                        clipboardTint(cardColor), glow)
                    else arrayOf<android.graphics.drawable.Drawable>(clipboardTint(cardColor))
                    card.background = TopRoundDrawable(Entry.PanelLayer(layers, null), radius, false)
                    FkLogBridge.d("miui: 剪切板卡片被宿主播回，已复位 #" + counter[0])
                }
                return true
            }
        })
    }

    /** 按资源 id 名找节点（剪切板弹层的节点名是稳定的） */
    private fun findByName(root: View, name: String): View? {
        var out: View? = null
        fun walk(v: View) {
            if (out != null) return
            val n = if (v.id == View.NO_ID) "" else runCatching {
                v.resources.getResourceEntryName(v.id)
            }.getOrDefault("")
            if (n == name) {
                out = v
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    /** 剪切板最外层的卡片：优先认 inside_view，退路是第一个铺满宽度、带纯色/渐变背景的 ViewGroup */
    private fun findClipboardCard(root: View): View? {
        val fullW = root.width
        fun wideEnough(v: View) = fullW <= 0 || v.width >= fullW * 0.8f
        (findByName(root, "inside_view") as? ViewGroup)?.let {
            if (it !== root && wideEnough(it)) return it
        }
        var found: View? = null
        fun walk(v: View, depth: Int) {
            if (found != null || depth > 6) return
            if (v is ViewGroup && v !== root) {
                val bg = v.background
                if (bg is android.graphics.drawable.ColorDrawable ||
                    bg is android.graphics.drawable.GradientDrawable
                ) {
                    found = v
                    return
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        return found?.takeIf { it !== root && wideEnough(it) }
    }

    /**
     * 深色模式逐项配色 —— 取值全部来自澎湃剪切板插件自带的 values-night 资源
     * （MIUIFrequentPhrase.apk 的 input_method_clipboard_* / select_tab_text_color_*）：
     *  - inside_view 卡片底          #EEF0F1 / night #161718 → 用皮肤面板色（跟键盘同色）
     *  - 标题胶囊容器 clipboard_view_title_bg  #0A000000 / night #7F252627
     *  - 选中标签胶囊 phrase_tab_selected_color #FFFFFF / night #2C2C2C
     *  - 标签文字 select_tab_text_color_clipboard_title #CC000000 / night #E5FFFFFF
     *  - 分隔线 division_line_color  #1A000000 / night #1AFFFFFF
     *  - 条目底 phrase_item_bg       #FFFFFF / night #2C2C2C（按下 #23FFFFFF）
     *  - 说明文字 across_devices_tip #99000000 / night #99FFFFFF
     *  - 图标 pack_up_icon / delete_icon：night 是另一套矢量（#616366 圆底 + #FFFFFF 字形），
     *    亮色版本是 #FFFFFF 圆底 + #000000 字形，所以用「白→#616366、黑→白」的线性映射复刻，
     *    不能整张 SRC_IN 染色（会糊成实心圆）
     */
    private fun restyleClipboardForDark(root: View, card: View, panel: Int) {
        val surface = NIGHT_SURFACE
        fun walk(v: View) {
            when {
                v === card -> Unit
                v is ViewGroup && runCatching {
                    v.id != View.NO_ID &&
                        v.resources.getResourceEntryName(v.id) == "recycler_view"
                }.getOrDefault(false) -> {
                    listHost = java.lang.ref.WeakReference(v)
                }
                v is android.widget.ImageView -> {
                    val d = v.drawable
                    // 标题栏那两个按钮（收起 / 清空·添加）不管矢量还是位图都要反色，否则会留一个白圆
                    // 标题栏和按钮区一律反色（位图也是），词条列表里的缩略图不动
                    if (d != null) {
                        v.setColorFilter(android.graphics.ColorMatrixColorFilter(NIGHT_ICON_MATRIX))
                    }
                }
                v is android.widget.TextView -> {
                    if (v.background is android.graphics.drawable.StateListDrawable) {
                        // 分类标签「剪贴板 / 常用语」：选中胶囊 #616366，文字 #FFFFFF
                        styleTab(v)
                        darkTabIds.add(v.id)
                    } else {
                        v.setTextColor(textOnDark(v.currentTextColor))
                    }
                }
                else -> when (val bg = v.background) {
                    is android.graphics.drawable.GradientDrawable -> {
                        val c = bg.color?.defaultColor ?: 0
                        val a = Color.alpha(c)
                        when {
                            // 标题胶囊容器（有圆角、占整条高度）
                            v is ViewGroup && bg.cornerRadius > 10f -> bg.setColor(NIGHT_TITLE_BG)
                            // 分隔线 / 浅胶囊
                            a in 1..60 -> bg.setColor(NIGHT_DIVIDER)
                            a > 200 && luminance(c) > 0.85 -> bg.setColor(surface)
                        }
                    }
                    is android.graphics.drawable.ColorDrawable -> {
                        if (luminance(bg.color) > 0.85) bg.color = surface
                    }
                }
            }
            if (v is ViewGroup && v !== listHost?.get()) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        guardRoot = java.lang.ref.WeakReference(root)
        installTabGuard(root)
        hookTabTextColor()
    }

    /**
     * 「剪贴板 / 常用语」那个切换胶囊：宿主给的外框是固定 49px 圆角的圆角矩形，
     * 高度 140px 时看着就是个圆角方块。这里把外框圆角改成高度一半，做成真正的胶囊。
     */
    private fun capsuleizeTabContainer(tv: View) {
        val p = tv.parent as? ViewGroup ?: return
        val bg = p.background as? android.graphics.drawable.GradientDrawable ?: return
        val h = p.height
        if (h <= 0) return
        val want = h / 2f
        if (kotlin.math.abs(bg.cornerRadius - want) >= 0.5f) {
            bg.cornerRadius = want
            p.invalidate()
        }
    }

    /** 宿主每次切标签都会重设文字色（ColorStateList 里是深色），这里统一拦回白色 */
    private fun hookTabTextColor() {
        if (tabTextColorHooked || darkTabIds.isEmpty()) return
        val iface = ifaceRef ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                val cls = android.widget.TextView::class.java
                cls.declaredMethods.filter {
                    it.name == "setTextColor" && it.parameterCount == 1
                }.forEach { m ->
                    val isInt = m.parameterTypes[0] == Int::class.javaPrimitiveType
                    hook(iface, m, "miui_tabtext_" + m.parameterTypes[0].simpleName) { chain ->
                        val tv = chain.thisObject as? android.widget.TextView
                        if (tv != null && tv.id in darkTabIds) {
                            val arg: Any = if (isInt) NIGHT_ICON_GLYPH
                            else android.content.res.ColorStateList.valueOf(NIGHT_ICON_GLYPH)
                            return@hook chain.proceed(arrayOf(arg))
                        }
                        chain.proceed()
                    }
                }
                tabTextColorHooked = true
                FkLogBridge.d("miui: 标签文字色钩子已装")
            }.onFailure { FkLogBridge.e("miui: 标签文字色钩子失败", it) }
        }
    }

    private fun capsuleOf(color: Int, radius: Float) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    /** 列表里的一条词条：白卡片 → 深卡面，黑字 → 浅字 */
    private fun styleEntry(v: View) {
        if (v.background !in tabSelectors) darkenBg(v)
        when {
            v is android.widget.ImageView -> {
                val d = v.drawable
                if (d !is android.graphics.drawable.BitmapDrawable) {
                    v.setColorFilter(android.graphics.ColorMatrixColorFilter(NIGHT_ICON_MATRIX))
                }
            }
            v is android.widget.TextView -> {
                val c = v.currentTextColor
                if (luminance(c) < 0.25) v.setTextColor(textOnDark(c))
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) styleEntry(v.getChildAt(i))
    }

    /** 把浅色底改成深卡面：宿主是 selector → layer-list → shape 一层层包着的，得递归钻进去 */
    private fun darkenBg(v: View) {
        runCatching { darkenDrawable(v.background, 0) }
    }

    private fun darkenDrawable(d: android.graphics.drawable.Drawable?, depth: Int) {
        if (d == null || depth > 4) return
        when (d) {
            is android.graphics.drawable.GradientDrawable -> {
                val c = d.color?.defaultColor ?: return
                val a = Color.alpha(c)
                if (a > 200 && luminance(c) > 0.85) {
                    d.setColor(NIGHT_SURFACE)
                } else if (a in 1..60 && luminance(c) < 0.1) {
                    // 按下时那层 12% 黑在深卡面上看不见，换成 12% 白
                    d.setColor(0x1FFFFFFF)
                }
            }
            is android.graphics.drawable.StateListDrawable -> {
                for (i in 0 until d.stateCount) darkenDrawable(d.getStateDrawable(i), depth + 1)
            }
            is android.graphics.drawable.LayerDrawable -> {
                for (i in 0 until d.numberOfLayers) darkenDrawable(d.getDrawable(i), depth + 1)
            }
            is android.graphics.drawable.ColorDrawable -> {
                if (luminance(d.color) > 0.85) d.color = NIGHT_SURFACE
            }
        }
    }

    /**
     * 内框（选中态胶囊）统一成真正胶囊：递归钻进 selector / layer-list，把含圆角的
     * GradientDrawable 圆角改成视图高度的一半。只改圆角，不动颜色，亮暗两种皮肤都适用。
     */
    private fun roundTabSelector(tv: View) {
        val h = tv.height
        if (h <= 0) return
        val want = h / 2f
        fun dig(d: android.graphics.drawable.Drawable?, depth: Int) {
            if (d == null || depth > 4) return
            when (d) {
                is android.graphics.drawable.GradientDrawable -> {
                    if (kotlin.math.abs(d.cornerRadius - want) >= 0.5f) {
                        d.cornerRadius = want
                        tv.invalidate()
                    }
                }
                is android.graphics.drawable.StateListDrawable -> {
                    for (i in 0 until d.stateCount) dig(d.getStateDrawable(i), depth + 1)
                }
                is android.graphics.drawable.LayerDrawable -> {
                    for (i in 0 until d.numberOfLayers) dig(d.getDrawable(i), depth + 1)
                }
                is android.graphics.drawable.RippleDrawable -> {
                    dig(d.getDrawable(0), depth + 1)
                }
                else -> Unit
            }
        }
        runCatching { dig(tv.background, 0) }
    }

    /** 「剪贴板 / 常用语」这两个标签，不管亮暗都登记进来，好让守卫每帧兜圆角 */
    private fun registerClipboardTabs(root: View) {
        fun walk(v: View) {
            if (v is android.widget.TextView) {
                val n = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
                if (n == "clipboard_text" || n == "phrase_text") {
                    if (clipboardTabs.none { it === v }) clipboardTabs.add(v)
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        runCatching { walk(root) }
    }

    /** 给「剪贴板 / 常用语」上色：选中胶囊 #616366 + 文字 #FFFFFF */
    private fun styleTab(v: android.widget.TextView) {
        val r = if (v.height > 0) v.height / 2f else 56f
        val sel = android.graphics.drawable.StateListDrawable()
        sel.addState(intArrayOf(android.R.attr.state_selected), capsuleOf(NIGHT_ICON_RING, r))
        sel.addState(intArrayOf(android.R.attr.state_pressed), capsuleOf(NIGHT_ICON_RING, r))
        sel.addState(intArrayOf(), capsuleOf(android.graphics.Color.TRANSPARENT, r))
        v.background = sel
        tabSelectors.add(sel)
        v.setTextColor(NIGHT_ICON_GLYPH)
        if (clipboardTabs.none { it === v }) clipboardTabs.add(v)
    }

    /**
     * 宿主在弹出后还会自己再刷一遍标签的底色和文字色（白胶囊 + 黑字就是这么回来的），
     * 所以挂一个每帧的守卫：发现被改回去就立刻改回来。
     */
    private fun installTabGuard(root: View) {
        if (guardRoot?.get() == null) guardRoot = java.lang.ref.WeakReference(root)
        if (tabGuardInstalled) return
        tabGuardInstalled = true
        val g = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                listHost?.get()?.let { host ->
                    for (i in 0 until host.childCount) styleEntry(host.getChildAt(i))
                }
                for (tv in clipboardTabs) {
                    if (!tv.isAttachedToWindow) continue
                    runCatching { capsuleizeTabContainer(tv) }
                    if (!tabDarkMode) {
                        runCatching { roundTabSelector(tv) }
                        continue
                    }
                    var fixed = false
                    if (tv.currentTextColor != NIGHT_ICON_GLYPH) {
                        tv.setTextColor(NIGHT_ICON_GLYPH)
                        fixed = true
                    }
                    val bg = tv.background
                    if (bg == null || !tabSelectors.contains(bg)) {
                        styleTab(tv)
                        fixed = true
                    }
                    runCatching { roundTabSelector(tv) }
                    if (fixed && tabFixCount < 6) {
                        tabFixCount++
                        FkLogBridge.d(
                            "miui: 标签被宿主改回去了，已拉回 text#" +
                                Integer.toHexString(tv.currentTextColor) +
                                " bg=" + tv.background?.javaClass?.simpleName
                        )
                    }
                }
                return true
            }
        }
        runCatching { root.viewTreeObserver.addOnPreDrawListener(g) }
        tabGuard = g
    }

    private fun removeTabGuard() {
        val g = tabGuard ?: return
        tabGuard = null
        tabGuardInstalled = false
        clipboardTabs.clear()
        tabSelectors.clear()
        listHost = null
        darkTabIds.clear()
        runCatching { guardRoot?.get()?.viewTreeObserver?.removeOnPreDrawListener(g) }
        guardRoot = null
    }

    /** 深色文字：保留原来的不透明度，只把黑换成白（对应 night 资源里的 #E5FFFFFF / #99FFFFFF） */
    private fun textOnDark(c: Int): Int {
        val a = Color.alpha(c)
        if (a == 0) return c
        return when {
            luminance(c) < 0.25 -> if (a >= 0xCC) NIGHT_TEXT else 0x99FFFFFF.toInt()
            luminance(c) < 0.6 -> 0x99FFFFFF.toInt()
            else -> NIGHT_TEXT
        }
    }

    private fun blend(a: Int, b: Int, ratio: Float): Int {
        val ar = Color.red(a); val ag = Color.green(a); val ab = Color.blue(a)
        val br = Color.red(b); val bg = Color.green(b); val bb = Color.blue(b)
        val r = (ar + (br - ar) * ratio).toInt()
        val g = (ag + (bg - ag) * ratio).toInt()
        val bl = (ab + (bb - ab) * ratio).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    /** 诊断：把剪切板每个节点的颜色都打出来，方便逐项定深色配色 */
    private fun dumpClipboardDetail(v: View, depth: Int) {
        if (depth > 12) return
        val idName = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull() ?: "-"
        val bg = v.background
        val bgDesc = when (bg) {
            null -> "null"
            is android.graphics.drawable.ColorDrawable -> "color#" + Integer.toHexString(bg.color)
            is android.graphics.drawable.GradientDrawable ->
                "grad#" + (bg.color?.let { Integer.toHexString(it.defaultColor) } ?: "-") +
                    "/r=" + bg.cornerRadius
            else -> bg.javaClass.simpleName
        }
        val textDesc = if (v is android.widget.TextView) {
            " text#" + Integer.toHexString(v.currentTextColor) +
                " size=" + v.textSize.toInt() +
                " txt=" + runCatching { v.text?.toString()?.take(12) }.getOrNull()
        } else ""
        val tintDesc = if (v is android.widget.ImageView) {
            " tint=" + (v.imageTintList?.defaultColor?.let { Integer.toHexString(it) } ?: "-")
        } else ""
        FkLogBridge.d(
            "miui: D$depth " + v.javaClass.simpleName + " id=" + idName +
                " vis=" + v.visibility + " bg=" + bgDesc + textDesc + tintDesc +
                " rect=" + v.left + "," + v.top + "," + v.right + "," + v.bottom +
                " wh=" + v.width + "x" + v.height + " a=" + v.alpha
        )
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            dumpClipboardDetail(v.getChildAt(i), depth + 1)
        }
    }

    /** 量一下澎湃自己展开用了多久（万一它的动画不是 ValueAnimator 驱动的） */
    private fun measureExpand(popup: PopupWindow) {
        val cv = popup.contentView ?: return
        val begin = android.os.SystemClock.uptimeMillis()
        var last = -1
        var stable = 0
        var frames = 0
        val l = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                frames++
                val h = cv.height
                if (h == last) stable++ else {
                    stable = 0
                    last = h
                }
                val now = android.os.SystemClock.uptimeMillis()
                if (stable >= 3 || now - begin > 700) {
                    FkLogBridge.d(
                        "miui: 剪切板展开 实测=${now - begin}ms frames=$frames h=$h"
                    )
                    runCatching { cv.viewTreeObserver.removeOnPreDrawListener(this) }
                }
                return true
            }
        }
        runCatching { cv.viewTreeObserver.addOnPreDrawListener(l) }
    }

    private fun dumpBg(v: View?, depth: Int, tag: String) {
        v ?: return
        if (depth > 8) return
        val bg = v.background
        val c = bg?.let { runCatching { colorOfDrawable(it) }.getOrNull() }
        FkLogBridge.d(
            "miui: $tag$depth ${v.javaClass.simpleName} id=${v.id} vis=${v.visibility}" +
                " bg=${bg?.javaClass?.simpleName} c=${c?.let { Integer.toHexString(it) }}" +
                " r=${v.left},${v.top},${v.right},${v.bottom}"
        )
        if (v is ViewGroup) for (i in 0 until v.childCount) dumpBg(v.getChildAt(i), depth + 1, tag)
    }

    // ------------------------------------------- 跟剪切板同节奏的底栏扫色动画

    /** 录屏实测：澎湃剪切板展开约 230ms，收起约 110ms */

    /** 剪切板面板底色（用户指定，比键盘面板更深一档） */
    /** 剪切板面板跟随键盘做磨砂半透；关掉就回到实心色（模糊不生效时的兜底） */
    private const val FROST_CLIPBOARD = true

    private const val CLIPBOARD_PANEL = 0xFF0086FF.toInt()

    /** 图标那套两色：圆底 + 字形，标签也沿用这一对 */
    private const val NIGHT_ICON_RING = 0xFF555555.toInt()
    private const val NIGHT_ICON_GLYPH = 0xFFFFFFFF.toInt()

    /** 澎湃剪切板自带 values-night 的那套色 */
    private const val NIGHT_SURFACE = 0xFF555555.toInt()      // 词条卡片
    private const val NIGHT_TITLE_BG = 0x7F252627.toInt()     // pop_view_title_background
    private const val NIGHT_TEXT = 0xFFE5FFFFFF.toInt()       // list_view_item / tab text
    private const val NIGHT_DIVIDER = 0x1AFFFFFF.toInt()      // division_line_color
    private const val NIGHT_ITEM_PRESSED = 0x23FFFFFF.toInt() // phrase_item_pressed_bg

    /**
     * 复刻 night 版的图标矢量：亮色是 #FFFFFF 圆底 + #000000 字形，
     * night 是 #616366 圆底 + #FFFFFF 字形 → 逐通道线性映射 白→#616366、黑→白。
     */
    private val NIGHT_ICON_MATRIX = android.graphics.ColorMatrix(
        floatArrayOf(
            -0.6667f, 0f, 0f, 0f, 255f,
            0f, -0.6667f, 0f, 0f, 255f,
            0f, 0f, -0.6667f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f
        )
    )

    private const val WIPE_MS_OPEN = 230L
    private const val WIPE_MS_CLOSE = 110L

    private fun animatorScale(): Float = runCatching {
        val ctx = bottomAreaNow()?.context ?: return@runCatching 1f
        android.provider.Settings.Global.getFloat(
            ctx.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
    }.getOrDefault(1f)

    private fun wipeDuration(base: Long): Long {
        if (miuiClipAnimMs in 60..1200) return miuiClipAnimMs
        val scale = animatorScale()
        if (scale <= 0f) return 0L
        return (base * scale).toLong()
    }

    /** 直接当底栏自己的背景：底色是旧色，新色从右往左硬切铺过去，图标画在它上面不遮 */
    private class BarWipeDrawable(private val from: Int, private val to: Int) : Drawable() {
        private val paint = Paint()

        var progress = 0f
            set(value) {
                field = value
                invalidateSelf()
            }

        init {
            paint.isAntiAlias = false
            paint.isDither = false
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            paint.color = from
            canvas.drawRect(b, paint)
            if (progress <= 0f) return
            paint.color = to
            val left = b.left + (b.width() * (1f - progress.coerceIn(0f, 1f))).toInt()
            canvas.drawRect(left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), paint)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    private fun bottomAreaNow(): ViewGroup? =
        frames.values.asSequence().mapNotNull { it.third.get() as? ViewGroup }.firstOrNull()

    private fun animateBarTo(target: Int, baseMs: Long) {
        val area = bottomAreaNow()
        if (area == null || area.width <= 0 || area.height <= 0) {
            paintBottomBar(target)
            return
        }
        val duration = wipeDuration(baseMs)
        if (duration <= 0L) {
            paintBottomBar(target)
            return
        }
        val from = currentBarColor
        // 先把系统那边一次性染到位（图标 tint 也一起换好），再拿背景做扫色，
        // 这样图标始终在背景之上，不会出现被遮住/闪一下
        paintBottomBar(target)
        val d = BarWipeDrawable(from, target)
        area.background = d
        val curve = miuiClipInterpolator ?: PathInterpolator(0.4f, 0f, 0.2f, 1f)
        val begin = android.os.SystemClock.uptimeMillis()
        val step = object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - begin).toFloat() / duration)
                    .coerceIn(0f, 1f)
                d.progress = curve.getInterpolation(t)
                if (t < 1f) {
                    area.postOnAnimation(this)
                } else {
                    d.progress = 1f
                    paintBottomBar(target)
                }
            }
        }
        area.postOnAnimation(step)
    }

    // ------------------------------------------------- 工具

    private fun hook(
        iface: XposedInterface,
        m: Method,
        id: String,
        body: (XposedInterface.Chain) -> Any?,
    ): Boolean = runCatching {
        m.isAccessible = true
        iface.hook(m)
            .setId(id)
            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
            .intercept { chain ->
                runCatching { body(chain) }.getOrElse { e ->
                    FkLogBridge.e("miui: hook $id 内异常", e)
                    chain.proceed()
                }
            }
        true
    }.onFailure { FkLogBridge.e("miui: hook $id 安装失败", it) }.getOrDefault(false)

    // ---------------------------------------------- 尺寸补偿（照抄参考实现）

    private data class SpacerLayout(val height: Int, val weight: Float)

    private data class Update(
        val paddingBottom: Int? = null,
        val spacer: SpacerLayout? = null,
    ) {
        companion object {
            val NO_CHANGE = Update()
        }
    }

    /** 只拥有自己改过的值；宿主又写了一版就永久让位 */
    private class Compensation {
        private var originalPadding: Int? = null
        private var originalSpacer: SpacerLayout? = null
        private var relinquished = false

        val hasAdjustedPadding: Boolean get() = originalPadding != null

        fun reconcile(
            eligible: Boolean,
            navigationInset: Int?,
            paddingBottom: Int?,
            spacer: SpacerLayout?,
            useFlexibleSpacer: Boolean,
        ): Update {
            if (relinquished) return Update.NO_CHANGE
            if (originalPadding != null && paddingBottom == 0 &&
                navigationInset != null && navigationInset > 0
            ) originalPadding = navigationInset
            if (rewritten(paddingBottom, spacer)) return release(paddingBottom, spacer)
            if (!eligible || navigationInset == null || navigationInset <= 0 ||
                paddingBottom == null || spacer == null
            ) return release(paddingBottom, spacer)
            if (originalPadding == null && paddingBottom != navigationInset) return Update.NO_CHANGE

            val paddingUpdate = if (originalPadding == null) 0 else null
            originalPadding = navigationInset
            val spacerUpdate = if (useFlexibleSpacer) {
                if (spacer != FLEXIBLE) {
                    originalSpacer = spacer
                    FLEXIBLE
                } else null
            } else releaseSpacer(spacer)
            return if (paddingUpdate == null && spacerUpdate == null) Update.NO_CHANGE
            else Update(paddingUpdate, spacerUpdate)
        }

        fun release(paddingBottom: Int?, spacer: SpacerLayout?): Update {
            if (originalPadding == null && originalSpacer == null) return Update.NO_CHANGE
            if (rewritten(paddingBottom, spacer)) relinquished = true
            val paddingUpdate = originalPadding.takeIf { paddingBottom == 0 }
            originalPadding = null
            val spacerUpdate = releaseSpacer(spacer)
            return if (paddingUpdate == null && spacerUpdate == null) Update.NO_CHANGE
            else Update(paddingUpdate, spacerUpdate)
        }

        private fun rewritten(paddingBottom: Int?, spacer: SpacerLayout?): Boolean =
            (originalPadding != null && paddingBottom != null && paddingBottom != 0) ||
                (originalSpacer != null && spacer != null && spacer != FLEXIBLE)

        private fun releaseSpacer(current: SpacerLayout?): SpacerLayout? {
            val original = originalSpacer ?: return null
            originalSpacer = null
            return original.takeIf { current == FLEXIBLE }
        }

        private companion object {
            val FLEXIBLE = SpacerLayout(0, 1f)
        }
    }
}
