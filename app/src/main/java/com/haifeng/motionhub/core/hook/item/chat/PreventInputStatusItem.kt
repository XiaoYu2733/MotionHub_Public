package com.haifeng.motionhub.core.hook.item.chat

import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookBefore
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** 辅助功能/聊天/禁用输入状态上报：输入消息时不向好友发送“正在输入”状态。 */
@HookItem("辅助功能/聊天/不向对方展示对方正在输入")
class PreventInputStatusItem : BaseSwitchFunctionHookItem() {
    override fun getTips(): String =
        "在聊天输入框打字时不向对方展示「对方正在输入」状态"

    override fun isEnabledByDefault(): Boolean = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            PreventInputStatusManager.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        PreventInputStatusManager.featureActive = isEnabled
        PreventInputStatusManager.install()
    }
}

private object PreventInputStatusManager {
    private const val INPUT_MANAGER_CLASS =
        "com.kwai.kmp.imsdk.internal.logic.input.IMInputManager"

    @Volatile
    var featureActive: Boolean = false

    private var installed = false
    private val logged = AtomicBoolean(false)

    fun install() {
        if (installed) return
        installed = true
        val inputManager = INPUT_MANAGER_CLASS.toHostClassOrNull()
        if (inputManager == null) {
            HookEnv.log("PreventInputStatus: $INPUT_MANAGER_CLASS not found")
            return
        }
        // IMInputManager 旧版 c / 新版 a(String userId, int inputType, int inputState, long timeout, long lastReceive, callback)
        // inputState: 1=开始输入，0=取消输入；最终通过 passThrough 信令上报给服务器
        val legacy = HostVersion.isLegacy
        val names = if (legacy) listOf("c", "a") else listOf("a", "c")
        val sendInput = names.firstNotNullOfOrNull { name ->
            inputManager.findMethodOrNull {
                it.declaringClass == inputManager &&
                    it.name == name &&
                    it.parameterCount == 6 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[3] == Long::class.javaPrimitiveType &&
                    it.parameterTypes[4] == Long::class.javaPrimitiveType
            }
        }
        if (sendInput == null) {
            HookEnv.log("PreventInputStatus: IMInputManager sendInput not found")
            return
        }
        val methodName = sendInput.name
        sendInput.hookBefore { param ->
            if (!featureActive) return@hookBefore
            val inputState = param.args.getOrNull(2) as? Int
            param.result = null
            // 按成功回调调用方，避免上层等待或走失败重试
            val callback = param.args.getOrNull(5)
            if (callback != null) {
                runCatching {
                    val invoke = callback.javaClass.methods
                        .firstOrNull { it.name == "invoke" && it.parameterCount == 1 }
                        ?: return@runCatching
                    invoke.invoke(callback, null)
                }.onFailure { MotionLog.w("prevent input status callback failed: ${it.message}") }
            }
            if (logged.compareAndSet(false, true)) {
                MotionLog.i("prevent input status: suppressed input signal state=$inputState")
            }
        }
        HookEnv.log("PreventInputStatus: IMInputManager.$methodName hook installed")
    }
}
