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
    private var currentBarColor = 0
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
                val opaque = if (clipboardWasShowing) clipboardPanelColor()
                else 0xFF000000.toInt() or (c and 0x00FFFFFF)
                FkLogBridge.d(
                    "miui: 皮肤色落地 " + Integer.toHexString(opaque) +
                        " 当前=" + Integer.toHexString(currentBarColor)
                )
                if (opaque != currentBarColor) {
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
        runCatching { paintBottomBar() }
            .onFailure { FkLogBridge.e("miui: 底栏上色失败", it) }
        // 皮肤是在底栏建好之后才贴上去的，这里逐帧盯一会儿，把默认亮灰立刻换掉
        val anchor = bottomArea ?: root
        var frames = 0
        var stable = 0
        val poll = object : Runnable {
            override fun run() {
                if (!enabledNow()) return
                val c = if (clipboardWasShowing) clipboardPanelColor() else skinPanelColor()
                if (c != currentBarColor) {
                    runCatching { paintBottomBar(c) }
                        .onFailure { FkLogBridge.e("miui: 底栏补色失败", it) }
                    stable = 0
                } else {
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
        m.invoke(null, true, bg, content, content)
        currentBarColor = bg
        FkLogBridge.d(
            "miui: 底栏上色 bg=" + Integer.toHexString(bg) +
                " content=" + Integer.toHexString(content) +
                " override=" + (colorOverride != null)
        )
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
        val sampled = runCatching { sampleClipboardColor(popup) }.getOrNull()
        FkLogBridge.d(
            "miui: 剪切板打开 -> 采样色=" +
                (sampled?.let { Integer.toHexString(it) } ?: "null") +
                "，底栏跟随"
        )
        paintBottomBar(sampled)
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
            val bg = v.background ?: continue
            val c = runCatching { colorOfDrawable(bg) }.getOrNull() ?: continue
            if (Color.alpha(c) == 0) continue
            return 0xFF000000.toInt() or (c and 0x00FFFFFF)
        }
        return null
    }

    /** 剪切板面板色：深色皮肤统一压到 #121212，亮色皮肤还是跟键盘面板一致 */
    private fun clipboardPanelColor(): Int {
        val skin = skinPanelColor()
        return if (luminance(skin) < 0.55) CLIPBOARD_PANEL else skin
    }

    /** 当前皮肤的真实面板色：先看窗口上真贴的那层色，再问模块字段，最后退回配置文件 */
    private fun skinPanelColor(): Int {
        windowPanelColor()?.let { if (luminance(it) < 0.98) return it }
        val applied = Entry.appliedPanelColorNow()
        if (Color.alpha(applied) == 0xFF && luminance(applied) < 0.98) {
            return 0xFF000000.toInt() or (applied and 0x00FFFFFF)
        }
        val own = Entry.panelColorNow()
        if (own != 0) return 0xFF000000.toInt() or (own and 0x00FFFFFF)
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

    private fun onClipboardShown(popup: PopupWindow) {
        clipboardShowAt = android.os.SystemClock.uptimeMillis()
        runCatching { recolorClipboard(popup) }
        // 剪切板面板本身已经染成同一只色，底栏跟着它走就没有接缝
        paintBottomBar(clipboardPanelColor())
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
        val old = card.background
        val ownRadius = (old as? android.graphics.drawable.GradientDrawable)?.cornerRadius ?: 0f
        // 圆角跟输入法面板一致：自带圆角就用自带的，否则拷键盘面板的圆角
        val radius = if (ownRadius > 0f) ownRadius
        else (skinPanelRadiusPx().takeIf { it > 0f } ?: windowPanelRadius() ?: 0f)
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(panel)
        if (radius > 0f) bg.cornerRadius = radius
        card.background = bg
        if (radius > 0f) card.clipToOutline = true
        if (dark) restyleClipboardForDark(cv, card, panel)
        if (!clipboardDetailDumped) {
            clipboardDetailDumped = true
            dumpClipboardDetail(cv, 0)
        }
        FkLogBridge.d(
            "miui: 剪切板染色 panel=" + Integer.toHexString(panel) +
                " dark=" + dark + " r=" + radius + " 卡片=" + card.javaClass.simpleName
        )
    }

    /** 剪切板最外层的卡片：内容里第一个铺满宽度、带纯色/渐变背景的 ViewGroup */
    private fun findClipboardCard(root: View): View? {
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
        return found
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

    /** 给「剪贴板 / 常用语」上色：选中胶囊 #616366 + 文字 #FFFFFF */
    private fun styleTab(v: android.widget.TextView) {
        val r = if (v.height > 0) v.height / 2f else 49f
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
        if (tabGuardInstalled) return
        tabGuardInstalled = true
        val g = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                listHost?.get()?.let { host ->
                    for (i in 0 until host.childCount) styleEntry(host.getChildAt(i))
                }
                for (tv in clipboardTabs) {
                    if (!tv.isAttachedToWindow) continue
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
        if (depth > 8) return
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
                " rect=" + v.left + "," + v.top + "," + v.right + "," + v.bottom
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
    private const val CLIPBOARD_PANEL = 0xFF212121.toInt()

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
