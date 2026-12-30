package com.haifeng.motionhub.core.hook.item.home

import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** 辅助功能/主页/显示粉丝和关注真实数量：主页粉丝/关注等数量显示完整数字。 */
@HookItem("辅助功能/主页/显示粉丝和关注真实数量")
class ShowFansRealCountItem : BaseSwitchFunctionHookItem() {
    override fun isEnabledByDefault(): Boolean = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            FansRealCountManager.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        FansRealCountManager.featureActive = isEnabled
        FansRealCountManager.install()
    }
}

private object FansRealCountManager {
    private const val LEGACY_PRESENTER_CLASS = "y8l.x"
    private const val NEW_PRESENTER_CLASS = "sal.x"

    @Volatile
    var featureActive: Boolean = false

    private var installed = false
    private val logged = AtomicBoolean(false)

    fun install() {
        if (installed) return
        installed = true
        val legacy = HostVersion.isLegacy
        val presenterName = if (legacy) LEGACY_PRESENTER_CLASS else NEW_PRESENTER_CLASS
        val presenter = presenterName.toHostClassOrNull()
        if (presenter == null) {
            HookEnv.log("FansRealCount: $presenterName not found")
            return
        }
        // 旧版 qi(long)/ri(long)，新版 yi(long)/zi(long)：粉丝数 / 关注、获赞、朋友数
        val names = if (legacy) listOf("qi", "ri") else listOf("yi", "zi")
        for (name in names) {
            val format = presenter.findMethodOrNull {
                it.declaringClass == presenter &&
                    it.name == name &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == Long::class.javaPrimitiveType
            }
            format?.hookAfter { param ->
                if (!featureActive) return@hookAfter
                val value = param.args.getOrNull(0) as? Long ?: return@hookAfter
                param.result = value.toString()
                if (logged.compareAndSet(false, true)) {
                    MotionLog.i("real profile count: $presenterName.$name hook active")
                }
            }
            HookEnv.log("FansRealCount: $presenterName.$name hook installed=${format != null}")
        }
    }
}
