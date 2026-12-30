package com.haifeng.motionhub.core.hook.item.purify

import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookBefore
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** 辅助功能/聊天/禁用已读上报：私聊好友发送的消息不上报已读回执。 */
@HookItem("辅助功能/聊天/禁用已读上报")
class DisableReadReportItem : BaseSwitchFunctionHookItem() {
    override fun isEnabledByDefault(): Boolean = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            ReadReportDisabler.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        ReadReportDisabler.featureActive = isEnabled
        ReadReportDisabler.install()
    }
}

/**
 * 禁用私聊已读上报：
 * 拦截快手 KMP IM SDK 的 Message.Read / Message.ReadAll Klink 请求，
 * 阅读私聊好友消息时只在本地标记已读，不向服务器上报已读回执。
 */
object ReadReportDisabler {
    private const val MANAGER_CLASS =
        "com.kwai.kmp.imsdk.internal.logic.conversation.IMConversationManager"

    @Volatile
    var featureActive: Boolean = true

    private var installed = false
    private val loggedSingleRead = AtomicBoolean(false)
    private val loggedReadAll = AtomicBoolean(false)

    private val unitValue: Any? by lazy {
        val candidates = if (HostVersion.isLegacy) listOf("xkn.s1", "umn.s1") else listOf("umn.s1", "xkn.s1")
        candidates.firstNotNullOfOrNull { name ->
            runCatching {
                Class.forName(name, false, HookEnv.hostClassLoader)
                    .getDeclaredField("a").apply { isAccessible = true }.get(null)
            }.getOrNull()
        } ?: Unit
    }

    fun install() {
        if (installed) return
        installed = true
        val managerClass = MANAGER_CLASS.toHostClassOrNull()
        if (managerClass == null) {
            HookEnv.log("ReadReportDisabler: $MANAGER_CLASS not found")
            return
        }

        // sendConversationReadRequest：旧版 z0(tjb.a, long, Continuation)，新版 A0(skb.a, long, boolean, enn.a)
        val sendRead = managerClass.findMethodOrNull {
            it.declaringClass == managerClass && (
                (it.name == "z0" && it.parameterCount == 3 &&
                    it.parameterTypes[0].name == "tjb.a" &&
                    it.parameterTypes[1] == Long::class.javaPrimitiveType) ||
                    (it.name == "A0" && it.parameterCount == 4 &&
                        !it.parameterTypes[0].isPrimitive &&
                        it.parameterTypes[1] == Long::class.javaPrimitiveType &&
                        it.parameterTypes[2] == Boolean::class.javaPrimitiveType)
                )
        }
        if (sendRead != null) {
            val readName = sendRead.name
            sendRead.hookBefore { param ->
                if (!featureActive) return@hookBefore
                val target = param.args.getOrNull(0) ?: return@hookBefore
                val typeObj = runCatching {
                    target.javaClass.methods.firstOrNull { it.name == "c" && it.parameterCount == 0 }
                        ?.invoke(target)
                }.getOrNull()
                val typeName = typeObj?.toString()
                val typeValue = runCatching {
                    typeObj?.javaClass?.methods?.firstOrNull { it.name == "getValue" && it.parameterCount == 0 }
                        ?.invoke(typeObj) as? Int
                }.getOrNull()
                val isSingle = typeName == "SINGLE" || typeValue == 0
                if (isSingle) {
                    val targetId = runCatching {
                        target.javaClass.methods.firstOrNull { it.name == "b" && it.parameterCount == 0 }
                            ?.invoke(target)?.toString()
                    }.getOrNull()
                    if (loggedSingleRead.compareAndSet(false, true)) {
                        MotionLog.i("read report: suppressing private Message.Read (first target=$targetId)")
                    } else {
                        MotionLog.verbose("read report: suppress Message.Read target=$targetId seq=${param.args.getOrNull(1)}")
                    }
                    param.result = unitValue
                }
            }
            HookEnv.log("ReadReportDisabler: Message.Read hook installed ($readName)")
        } else {
            HookEnv.log("ReadReportDisabler: sendConversationReadRequest not found")
        }

        // 旧版 sendMessageReadAllRequest(A0(int, hln.a))：发送 Message.ReadAll
        val sendReadAllOld = managerClass.findMethodOrNull {
            it.declaringClass == managerClass && it.name == "A0" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1].name == "hln.a"
        }
        if (sendReadAllOld != null) {
            sendReadAllOld.hookBefore { param ->
                if (!featureActive) return@hookBefore
                if (loggedReadAll.compareAndSet(false, true)) {
                    MotionLog.i("read report: suppressing Message.ReadAll")
                }
                param.result = unitValue
            }
            HookEnv.log("ReadReportDisabler: Message.ReadAll hook installed (A0)")
        }

        // 新版 Message.ReadAll 统一走 alb.d.a(boolean, List, List, String, String, int, Continuation)
        if (HostVersion.isNew) {
            val readAllSender = "alb.d".toHostClassOrNull()
            val sendReadAllNew = readAllSender?.findMethodOrNull {
                it.declaringClass == readAllSender &&
                    it.name == "a" &&
                    it.parameterCount == 7 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[1].name == "java.util.List" &&
                    it.parameterTypes[2].name == "java.util.List" &&
                    it.parameterTypes[3] == String::class.java &&
                    it.parameterTypes[4] == String::class.java &&
                    it.parameterTypes[5] == Int::class.javaPrimitiveType
            }
            if (sendReadAllNew != null) {
                sendReadAllNew.hookBefore { param ->
                    if (!featureActive) return@hookBefore
                    val fake = createFakeReadAllResponse()
                    if (fake == null) {
                        MotionLog.w("read report: fake ReadAll response unavailable, skip suppression")
                        return@hookBefore
                    }
                    if (loggedReadAll.compareAndSet(false, true)) {
                        MotionLog.i("read report: suppressing Message.ReadAll (new klink)")
                    }
                    param.result = fake
                }
                HookEnv.log("ReadReportDisabler: Message.ReadAll hook installed (alb.d.a)")
            } else {
                HookEnv.log("ReadReportDisabler: new Message.ReadAll sender(alb.d.a) not found")
            }
        }
    }

    /**
     * 新版 markAllConversationAsReadWithReadPending 会强转返回值为 alb.j 并读取 qmb.t4，
     * 因此伪造一个 errorCode=0、响应为 qmb.t4(0) 的成功 PacketResponseData。
     */
    private fun createFakeReadAllResponse(): Any? = runCatching {
        val jClass = Class.forName("alb.j", false, HookEnv.hostClassLoader)
        val j = jClass.getDeclaredConstructor().newInstance()
        val t4Class = Class.forName("qmb.t4", false, HookEnv.hostClassLoader)
        val t4 = t4Class.getDeclaredConstructor(Long::class.javaPrimitiveType).newInstance(0L)
        val responseField = jClass.getDeclaredField("i").apply { isAccessible = true }
        responseField.set(j, t4)
        j
    }.onFailure { MotionLog.w("read report: create fake ReadAll response failed: ${it.message}") }.getOrNull()
}
