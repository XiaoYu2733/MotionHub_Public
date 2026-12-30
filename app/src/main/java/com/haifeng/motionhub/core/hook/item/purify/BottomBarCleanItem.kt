package com.haifeng.motionhub.core.hook.item.purify

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.haifeng.motionhub.R
import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.config.Config
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.allFields
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull

/** 净化/主页/底栏精简：隐藏底栏的首页、精选、加号、消息入口；「我」固定保留。 */
@HookItem("净化/主页/底栏精简")
class BottomBarCleanItem : BaseSwitchFunctionHookItem() {
    override fun getTips(): String =
        "精简快手首页底栏：可隐藏首页、精选、加号、消息；「我」固定保留不可精简"

    override fun isEnabledByDefault(): Boolean = true
    override val hasSettingsPage: Boolean get() = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            BottomBarCleaner.featureActive = value
            BottomBarCleaner.refreshTopActivity()
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        BottomBarCleaner.featureActive = isEnabled
        BottomBarCleaner.install()
    }
}

/**
 * 净化/主页/底栏精简：
 * 通过隐藏快手首页 KCube 底栏的 TabView（保留播放/页面树，不影响页面切换）
 * 以及中间的 BottomBarShootView（加号发布按钮）实现底栏精简。
 * 「我」固定保留，不会隐藏。
 */
object BottomBarCleaner {
    private const val TAB_VIEW_CLASS =
        "com.yxcorp.gifshow.homepage.kcube.actionbar.bottom.widget.BottomTabView"
    private const val SHOOT_VIEW_CLASS =
        "com.kwai.feature.api.feed.home.wrapper.kcube.widget.BottomBarShootView"
    private const val HOME_ACTIVITY = "com.yxcorp.gifshow.HomeActivity"
    private const val HOME_ROOT_FRAGMENT = "com.yxcorp.gifshow.homeroot.HomeRootFragment"

    @Volatile
    var featureActive: Boolean = true

    private var installed = false

    fun install() {
        if (installed) return
        installed = true

        val tabClass = TAB_VIEW_CLASS.toHostClassOrNull()
        if (tabClass != null) {
            // 只 hook 目标类自己声明的 onLayout，避免误 hook View.onAttachedToWindow
            tabClass.findMethodOrNull {
                it.declaringClass == tabClass && it.name == "onLayout" && it.parameterCount == 5 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.hookAfter { p -> (p.thisObject as? View)?.let(::applyTabView) }
            HookEnv.log("BottomBarCleaner: BottomTabView hooks installed")
        } else {
            HookEnv.log("BottomBarCleaner: $TAB_VIEW_CLASS not found")
        }

        val shootClass = SHOOT_VIEW_CLASS.toHostClassOrNull()
        if (shootClass != null) {
            shootClass.findMethodOrNull {
                it.declaringClass == shootClass && it.name == "onLayout" && it.parameterCount == 5 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.hookAfter { p -> (p.thisObject as? View)?.let(::applyShootView) }
            HookEnv.log("BottomBarCleaner: BottomBarShootView hooks installed")
        } else {
            HookEnv.log("BottomBarCleaner: $SHOOT_VIEW_CLASS not found")
        }

        HOME_ACTIVITY.toHostClassOrNull()?.let { cls ->
            cls.findMethodOrNull {
                it.declaringClass == cls && it.name == "onResume" && it.parameterCount == 0
            }?.hookAfter { p -> (p.thisObject as? Activity)?.let(::refreshActivity) }
        }

        HOME_ROOT_FRAGMENT.toHostClassOrNull()?.let { cls ->
            cls.findMethodOrNull {
                it.declaringClass == cls && it.name == "onResume" && it.parameterCount == 0
            }?.hookAfter { p ->
                val fragment = p.thisObject ?: return@hookAfter
                val activity = runCatching {
                    fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                }.getOrNull()
                if (activity != null) refreshActivity(activity)
            }
        }
    }

    fun refreshTopActivity() {
        val activity = HookEnv.topActivity ?: return
        refreshActivity(activity)
    }

    private fun refreshActivity(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        HookEnv.runOnUi {
            val root = runCatching { activity.window?.decorView }.getOrNull() ?: return@runOnUi
            traverse(root)
            val layouts = ArrayList<View>()
            collectTabLayouts(root, layouts)
            layouts.forEach(::applyTabLayout)
        }
    }

    private fun traverse(view: View?) {
        if (view == null) return
        val name = view.javaClass.name
        if (name == TAB_VIEW_CLASS) {
            applyTabView(view)
        } else if (name == SHOOT_VIEW_CLASS) {
            applyShootView(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                traverse(view.getChildAt(i))
            }
        }
    }

    private data class TabInfo(val type: String?, val id: String?, val text: String?)

    private fun resolveTabInfo(view: View): TabInfo {
        var type: String? = null
        var id: String? = null
        val tabNode = runCatching {
            view.javaClass.allFields().firstOrNull { it.name == "I" }
                ?.apply { isAccessible = true }?.get(view)
        }.getOrNull()
        if (tabNode != null) {
            val identifier = runCatching {
                tabNode.javaClass.methods.firstOrNull { it.name == "g1" && it.parameterCount == 0 }
                    ?.invoke(tabNode)
            }.getOrNull()
            if (identifier != null) {
                type = readIdentifier(identifier, "type")
                id = readIdentifier(identifier, "id")
            }
        }
        val text = runCatching {
            view.javaClass.methods.firstOrNull { it.name == "getText" && it.parameterCount == 0 }
                ?.invoke(view)?.toString()
        }.getOrNull()
        return TabInfo(type, id, text)
    }

    private fun readIdentifier(identifier: Any, name: String): String? {
        val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
        val viaGetter = runCatching {
            identifier.javaClass.methods.firstOrNull {
                it.parameterCount == 0 && (it.name == getter || it.name == name)
            }?.invoke(identifier) as? String
        }.getOrNull()
        if (!viaGetter.isNullOrEmpty()) return viaGetter
        return runCatching {
            identifier.javaClass.allFields().firstOrNull { it.name == name }
                ?.apply { isAccessible = true }?.get(identifier) as? String
        }.getOrNull()
    }

    private fun applyTabView(view: View) {
        runCatching {
            val info = resolveTabInfo(view)
            val hide = featureActive && BottomBarConfig.shouldHideTab(info.type, info.id, info.text)
            val container = findTabContainer(view)
            if (container == null) {
                if (hide) MotionLog.verbose("bottombar: tab container not found for id=${info.id} type=${info.type} text=${info.text}")
                return
            }
            val hiddenByUs = container.getTag(R.id.motionhub_bottombar_hidden_tag) == true
            var changed = false
            if (hide) {
                if (container.visibility != View.GONE) {
                    container.setTag(R.id.motionhub_bottombar_hidden_tag, true)
                    container.visibility = View.GONE
                    changed = true
                    MotionLog.verbose("bottombar: hidden tab id=${info.id} type=${info.type} text=${info.text}")
                }
            } else if (hiddenByUs) {
                container.setTag(R.id.motionhub_bottombar_hidden_tag, false)
                container.visibility = View.VISIBLE
                changed = true
                MotionLog.verbose("bottombar: restored tab id=${info.id} type=${info.type} text=${info.text}")
            }
            if (changed) {
                findTabLayout(container)?.let(::applyTabLayout)
            }
        }.onFailure { MotionLog.w("bottombar applyTabView failed: ${it.message}") }
    }

    private fun findTabContainer(view: View): View? {
        var node: View? = view
        while (node != null) {
            val name = node.javaClass.name
            if (name.endsWith("\$TabView")) {
                return node
            }
            node = node.parent as? View
        }
        return null
    }

    private fun applyShootView(view: View) {
        runCatching {
            val hide = featureActive && BottomBarConfig.isHidePublish()
            val hiddenByUs = view.getTag(R.id.motionhub_bottombar_hidden_tag) == true
            var changed = false
            if (hide) {
                if (view.visibility != View.GONE) {
                    view.setTag(R.id.motionhub_bottombar_hidden_tag, true)
                    view.visibility = View.GONE
                    changed = true
                    MotionLog.verbose("bottombar: hidden publish camera view")
                }
            } else if (hiddenByUs) {
                view.setTag(R.id.motionhub_bottombar_hidden_tag, false)
                view.visibility = View.VISIBLE
                changed = true
                MotionLog.verbose("bottombar: restored publish camera view")
            }
            if (changed) {
                val layouts = ArrayList<View>()
                runCatching { view.rootView }.getOrNull()?.let { collectTabLayouts(it, layouts) }
                layouts.forEach(::applyTabLayout)
            }
        }.onFailure { MotionLog.w("bottombar applyShootView failed: ${it.message}") }
    }

    private fun findTabLayout(view: View): View? {
        var node: View? = view
        while (node != null) {
            if (node.javaClass.name.endsWith("BottomActionBarTabLayout")) return node
            node = node.parent as? View
        }
        return null
    }

    private fun collectTabLayouts(view: View?, out: MutableList<View>) {
        if (view == null) return
        if (view.javaClass.name.endsWith("BottomActionBarTabLayout")) out += view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectTabLayouts(view.getChildAt(i), out)
        }
    }

    private fun collectTabViews(view: ViewGroup, out: MutableList<View>) {
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            if (child.javaClass.name.endsWith("\$TabView")) {
                out += child
            } else if (child is ViewGroup) {
                collectTabViews(child, out)
            }
        }
    }

    /**
     * 修复精简底栏后的空位：
     * 快手的 BottomActionBarTabLayout 在有加号时会按 tabCount+1 均分并在中间 TabView 上加 leftMargin，
     * 隐藏加号/隐藏部分 Tab 后仍保留该占位，导致大块空白。这里在精简状态下关闭宿主占位，
     * 并让所有可见 Tab 重新均分整行宽度；取消精简时恢复宿主默认布局。
     */
    private fun applyTabLayout(tabLayout: View) {
        runCatching {
            val tabs = ArrayList<View>()
            if (tabLayout is ViewGroup) collectTabViews(tabLayout, tabs)
            if (tabs.isEmpty()) return
            val visibleTabs = tabs.filter { it.visibility != View.GONE }
            val anyTabHidden = visibleTabs.size < tabs.size
            val cameraVisible = !(featureActive && BottomBarConfig.isHidePublish())
            val manage = anyTabHidden || !cameraVisible
            val setHasShoot = tabLayout.javaClass.methods.firstOrNull {
                it.name == "setHasShootButton" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }
            if (!manage) {
                if (tabLayout.getTag(R.id.motionhub_bottombar_layout_tag) == true) {
                    for (tv in tabs) {
                        val lp = tv.layoutParams as? LinearLayout.LayoutParams ?: continue
                        lp.width = 0
                        lp.weight = 1f
                        lp.leftMargin = 0
                        lp.rightMargin = 0
                        tv.layoutParams = lp
                    }
                    runCatching { setHasShoot?.invoke(tabLayout, true) }
                    tabLayout.setTag(R.id.motionhub_bottombar_layout_tag, false)
                    tabLayout.requestLayout()
                }
                return
            }
            tabLayout.setTag(R.id.motionhub_bottombar_layout_tag, true)
            runCatching { setHasShoot?.invoke(tabLayout, false) }
            val width = tabLayout.width.takeIf { it > 0 }
                ?: tabLayout.resources.displayMetrics.widthPixels
            val gapIndex = visibleTabs.size / 2
            val gap = if (cameraVisible && visibleTabs.size >= 2) {
                width / (visibleTabs.size + 1)
            } else {
                0
            }
            visibleTabs.forEachIndexed { index, tv ->
                val lp = tv.layoutParams as? LinearLayout.LayoutParams ?: return@forEachIndexed
                lp.width = 0
                lp.weight = 1f
                lp.leftMargin = if (index == gapIndex && gap > 0) gap else 0
                lp.rightMargin = 0
                tv.layoutParams = lp
            }
            tabLayout.requestLayout()
        }.onFailure { MotionLog.w("bottombar applyTabLayout failed: ${it.message}") }
    }
}

/** 净化/主页/底栏精简 的开关配置。 */
object BottomBarConfig {
    private const val KEY_HIDE_HOME = "bottombar_hide_home"
    private const val KEY_HIDE_FEATURE = "bottombar_hide_feature"
    private const val KEY_HIDE_PUBLISH = "bottombar_hide_publish"
    private const val KEY_HIDE_MSG = "bottombar_hide_msg"

    fun isHideHome(): Boolean = read(KEY_HIDE_HOME)
    fun setHideHome(value: Boolean) = write(KEY_HIDE_HOME, value)

    fun isHideFeature(): Boolean = read(KEY_HIDE_FEATURE)
    fun setHideFeature(value: Boolean) = write(KEY_HIDE_FEATURE, value)

    fun isHidePublish(): Boolean = read(KEY_HIDE_PUBLISH)
    fun setHidePublish(value: Boolean) = write(KEY_HIDE_PUBLISH, value)

    fun isHideMsg(): Boolean = read(KEY_HIDE_MSG)
    fun setHideMsg(value: Boolean) = write(KEY_HIDE_MSG, value)

    /**
     * 判断某个底栏 tab 是否应被隐藏。
     * 「我」固定保留，任何时候都不会被隐藏。
     */
    fun shouldHideTab(type: String?, id: String?, text: String?): Boolean {
        val t = type?.trim()?.lowercase().orEmpty()
        val i = id?.trim()?.lowercase().orEmpty()
        val label = text?.replace("\n", "")?.trim().orEmpty()

        // 我 不可被精简
        if (t == "ato_me" || i == "me" || label == "我" || label.equals("Me", ignoreCase = true)) {
            return false
        }
        return when {
            t == "con_tophome" || i == "tophome" ||
                label == "首页" || label == "首頁" || label.equals("Home", ignoreCase = true) -> isHideHome()
            t == "ato_feature" || i == "feature" ||
                label == "精选" || label == "精選" || label.equals("Featured", ignoreCase = true) -> isHideFeature()
            t == "ato_msg" || i == "msg" || t == "ato_message" || i == "message" ||
                label == "消息" || label.equals("Message", ignoreCase = true) -> isHideMsg()
            else -> false
        }
    }

    private fun read(key: String): Boolean =
        runCatching { Config.getBoolean(key, false) }.getOrDefault(false)

    private fun write(key: String, value: Boolean) {
        Config.putBoolean(key, value)
        Config.flush()
    }
}
