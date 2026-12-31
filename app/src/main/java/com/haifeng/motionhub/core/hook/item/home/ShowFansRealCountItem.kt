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
    @Volatile
    var featureActive: Boolean = false

    private var installed = false
    private val logged = AtomicBoolean(false)

    fun install() {
        if (installed) return
        installed = true
        if (!HostVersion.isSupported()) return
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        val presenterName = if (isLegacy) "y8l.x" else "sal.x"
        val presenter = presenterName.toHostClassOrNull()
        if (presenter == null) {
            HookEnv.log("FansRealCount: $presenterName not found")
            return
        }
        // 粉丝数 / 关注、获赞、朋友数格式化入口
        val names = listOf(
            if (isLegacy) "qi" else "yi",
            if (isLegacy) "ri" else "zi",
        )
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
