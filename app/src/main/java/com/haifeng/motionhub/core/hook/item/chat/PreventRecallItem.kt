package com.haifeng.motionhub.core.hook.item.chat

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.hook.hookBefore
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.callMethod
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.getFieldValueOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val RECALLED_TEXT = "该消息已撤回"

private data class RecallConversion(
    val className: String,
    val methodName: String,
    val paramTypeName: String,
    val typeFactory: Boolean = false,
)

/** 辅助功能/聊天/消息防撤回：对方撤回消息后仍展示原始消息内容，并在气泡上贴上“该消息已撤回”标签（自己撤回的不拦截）。 */
@HookItem("辅助功能/聊天/消息防撤回")
class PreventRecallItem : BaseSwitchFunctionHookItem() {
    override fun isEnabledByDefault(): Boolean = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            PreventRecallManager.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        PreventRecallManager.featureActive = isEnabled
        PreventRecallManager.install()
    }
}

private object PreventRecallManager {
    private const val MESSAGE_STORAGE_CLASS =
        "com.kwai.kmp.imsdk.internal.logic.message.storage.IMMessageStorage"
    private const val RECALLED_MSG_CLASS = "com.kwai.imsdk.msg.RecalledMsg"
    private const val K_RECALLED_MSG_CLASS = "com.yxcorp.gifshow.message.sdk.message.KRecalledMsg"
    private const val CURRENT_USER_CLASS = "com.kwai.framework.model.user.QCurrentUser"

    @Volatile
    var featureActive: Boolean = false

    private var installed = false
    private val logged = AtomicBoolean(false)
    private val loggedCache = AtomicBoolean(false)
    private val loggedMiss = AtomicBoolean(false)
    private val loggedStorage = AtomicBoolean(false)
    private val loggedBadge = AtomicBoolean(false)

    fun install() {
        if (installed) return
        installed = true
        if (!HostVersion.isSupported()) return

        // 新架构 KMP 消息 -> 应用消息转换入口：消息列表/聊天刷新/插件转换
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        val conversions = if (isLegacy) {
            listOf(
                RecallConversion("jpj.a", "y", "com.kwai.imsdk.msg.KwaiMsg"),
                RecallConversion("kzj.j", "c", "com.kwai.imsdk.msg.KwaiMsg"),
                RecallConversion("gta.e", "a", "kta.a"),
                RecallConversion("n6k.a", "a", "kta.a", typeFactory = true),
            )
        } else {
            listOf(
                RecallConversion("x0k.j", "c", "com.kwai.imsdk.msg.KwaiMsg"),
                RecallConversion("vqj.a", "y", "com.kwai.imsdk.msg.KwaiMsg"),
                RecallConversion("fua.e", "a", "jua.a"),
                RecallConversion("b8k.a", "a", "jua.a", typeFactory = true),
            )
        }
        var conversionHooks = 0
        for (conversion in conversions) {
            val hooked = if (conversion.typeFactory) hookTypeFactory(conversion) else hookConversion(conversion)
            if (hooked) conversionHooks++
        }

        // KMP 本地消息入库保护：对方撤回时若本地已缓存原始消息，不再让撤回消息覆盖数据库
        hookStorage("l")
        hookStorage("m")

        // 会话列表/通知摘要：还原成功用原始摘要，未还原的撤回消息显示统一文案
        val recalledClass = K_RECALLED_MSG_CLASS.toHostClassOrNull()
        val summaryMethod = recalledClass?.findMethodOrNull {
            it.declaringClass == recalledClass &&
                it.name == "getSummary" &&
                it.parameterCount == 0
        }
        summaryMethod?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val message = param.thisObject ?: return@hookAfter
            val origin = OriginalMessageCache.find(message) ?: originMessage(message)
            val summary = origin?.let {
                runCatching { it.callMethod("getSummary") as? String }.getOrNull()
            }
            param.result = summary?.takeIf { it.isNotBlank() } ?: RECALLED_TEXT
        }

        // 聊天气泡撤回提示统一显示“该消息已撤回”
        val recalledBase = RECALLED_MSG_CLASS.toHostClassOrNull()
        val noticeMethod = recalledBase?.findMethodOrNull {
            it.declaringClass == recalledBase &&
                it.name == "getNotice" &&
                it.parameterCount == 0
        }
        noticeMethod?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val notice = param.result ?: return@hookAfter
            runCatching {
                val textField = notice.javaClass.getDeclaredField("b").apply { isAccessible = true }
                textField.set(notice, RECALLED_TEXT)
                val spanField = notice.javaClass.getDeclaredField("a").apply { isAccessible = true }
                spanField.set(notice, emptyList<Any>())
            }
        }
        // 撤回气泡不再追加“重新编辑”链接，只显示统一文案
        val recallHelperName = if (isLegacy) "vak.d2" else "jck.j2"
        val recallHelper = recallHelperName.toHostClassOrNull()
        val isSelfSender = recallHelper?.findMethodOrNull {
            it.declaringClass == recallHelper &&
                it.name == "g" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].name == "com.kwai.imsdk.msg.KwaiMsg"
        }
        isSelfSender?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val arg = param.args.getOrNull(0) ?: return@hookAfter
            if ((param.result as? Boolean) == true && isRecalledMessage(arg)) {
                param.result = false
            }
        }

        // 所有消息气泡的统一绑定入口
        val presenterClassName = if (isLegacy) "wuj.i" else "jwj.i"
        val presenterMethodName = if (isLegacy) "d2" else "a2"
        val presenterBase = presenterClassName.toHostClassOrNull()
        val presenterBindMethod = presenterBase?.findMethodOrNull {
            it.declaringClass == presenterBase &&
                it.name == presenterMethodName &&
                it.parameterCount == 3 &&
                it.parameterTypes[0].name == "com.kwai.imsdk.msg.KwaiMsg"
        }
        presenterBindMethod?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            runCatching {
                RecallBadge.apply(param.thisObject, param.args.getOrNull(0))
            }.onFailure {
                if (loggedBadge.compareAndSet(false, true)) {
                    MotionLog.w("prevent recall: badge attach failed: ${it.message}")
                }
            }
        }

        HookEnv.log(
            "PreventRecall: hooks installed (conversion=$conversionHooks, summary=${summaryMethod != null}, " +
                "notice=${noticeMethod != null}, selfSender=$recallHelperName.${isSelfSender != null}, " +
                "presenter=$presenterClassName.$presenterMethodName=${presenterBindMethod != null})"
        )
    }

    private fun hookConversion(spec: RecallConversion): Boolean {
        val cls = spec.className.toHostClassOrNull() ?: return false
        val method = cls.findMethodOrNull {
            it.declaringClass == cls &&
                it.name == spec.methodName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].name == spec.paramTypeName
        } ?: return false
        val label = "${spec.className}.${spec.methodName}"
        method.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val replaced = restoreOriginMessage(param.result, label) ?: return@hookAfter
            param.result = replaced
        }
        return true
    }

    private fun hookTypeFactory(spec: RecallConversion): Boolean {
        val cls = spec.className.toHostClassOrNull() ?: return false
        val method = cls.findMethodOrNull {
            it.declaringClass == cls &&
                it.name == spec.methodName &&
                it.parameterCount == 2 &&
                it.parameterTypes[0].name == spec.paramTypeName &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: return false
        val label = "${spec.className}.${spec.methodName}"
        method.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val replaced = restoreOriginMessage(param.result, label) ?: return@hookAfter
            param.result = replaced
        }
        return true
    }

    private fun hookStorage(methodName: String) {
        val storage = MESSAGE_STORAGE_CLASS.toHostClassOrNull() ?: return
        val saveMethod = storage.findMethodOrNull {
            it.declaringClass == storage &&
                it.name == methodName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0].name == "java.util.List"
        }
        saveMethod?.hookBefore { param ->
            if (!featureActive) return@hookBefore
            val list = param.args.getOrNull(0) as? List<*> ?: return@hookBefore
            var dropped = 0
            val filtered = ArrayList<Any?>(list.size)
            for (item in list) {
                if (item != null && isOtherRecallMessage(item) &&
                    OriginalMessageCache.find(item) != null
                ) {
                    dropped++
                } else {
                    filtered.add(item)
                }
            }
            if (dropped > 0) {
                param.args[0] = filtered
                if (loggedStorage.compareAndSet(false, true)) {
                    MotionLog.i("prevent recall: skipped saving recall overwrite, dropped=$dropped")
                }
            }
        }
    }

    private fun restoreOriginMessage(message: Any?, source: String): Any? {
        message ?: return null
        if (!isRecalledMessage(message)) {
            OriginalMessageCache.remember(message)
            return null
        }
        // 自己主动撤回的消息不恢复，继续显示撤回提示
        val sender = senderOf(message)
        val myId = currentUserId()
        if (!myId.isNullOrEmpty() && sender == myId) return null
        // 优先使用此前缓存的原始消息对象，不依赖撤回包内是否携带原消息内容
        val cached = OriginalMessageCache.find(message)
        if (cached != null) {
            if (loggedCache.compareAndSet(false, true)) {
                val seq = runCatching { message.callMethod("getSeq") }.getOrNull()
                MotionLog.i("prevent recall: restored recalled message from cache seq=$seq source=$source")
            }
            RestoredRecallTracker.mark(message)
            RestoredRecallTracker.mark(cached)
            return cached
        }
        val origin = originMessage(message) ?: run {
            ensureRecallContentParsed(message)
            originMessage(message)
        }
        if (origin == null) {
            if (loggedMiss.compareAndSet(false, true)) {
                val seq = runCatching { message.callMethod("getSeq") }.getOrNull()
                MotionLog.w("prevent recall: failed to restore msg from $source seq=$seq sender=$sender")
            }
            return null
        }
        OriginalMessageCache.remember(origin)
        if (logged.compareAndSet(false, true)) {
            val seq = runCatching { message.callMethod("getSeq") }.getOrNull()
            val type = msgTypeOf(origin)
            MotionLog.i("prevent recall: restored recalled message from origin seq=$seq type=$type source=$source")
        }
        RestoredRecallTracker.mark(message)
        return origin
    }

    private fun ensureRecallContentParsed(message: Any) {
        val parsed = runCatching {
            var cls: Class<*>? = message.javaClass
            while (cls != null) {
                val field = runCatching {
                    cls!!.getDeclaredField("mRecalledMessage").apply { isAccessible = true }
                }.getOrNull()
                if (field != null) return@runCatching field.get(message) != null
                cls = cls.superclass
            }
            false
        }.getOrDefault(false)
        if (parsed) return
        val bytes = runCatching { message.callMethod("getContentBytes") as? ByteArray }.getOrNull()
        if (bytes != null && bytes.isNotEmpty()) {
            runCatching { message.callMethod("handleContent", bytes) }
        }
    }

    private fun originMessage(message: Any): Any? {
        val sender = senderOf(message)
        val myId = currentUserId()
        // 自己主动撤回的消息不恢复
        if (!myId.isNullOrEmpty() && sender == myId) return null
        val origin = runCatching { message.callMethod("getOriginMsg") }.getOrNull() ?: return null
        // 文本消息若未携带原始内容则不替换，避免出现空气泡
        val msgType = msgTypeOf(origin)
        if (msgType == 0) {
            val text = runCatching { origin.callMethod("getText") as? String }.getOrNull()
            if (text.isNullOrEmpty()) return null
        }
        return origin
    }

    private fun msgTypeOf(obj: Any): Int? {
        val direct = runCatching { obj.callMethod("getMsgType") as? Int }.getOrNull()
        return direct ?: runCatching { obj.callMethod("F") as? Int }.getOrNull()
    }

    private fun senderOf(obj: Any): String? {
        val direct = runCatching { obj.callMethod("getSender") as? String }.getOrNull()
        return direct ?: runCatching { obj.callMethod("n") as? String }.getOrNull()
    }

    private fun isRecalledMessage(obj: Any): Boolean {
        if (generateSequence(obj.javaClass) { it.superclass }.any { cls ->
                cls.name == RECALLED_MSG_CLASS || cls.name == K_RECALLED_MSG_CLASS
            }
        ) return true
        return msgTypeOf(obj) == 11
    }

    private fun isOtherRecallMessage(message: Any): Boolean {
        val msgType = msgTypeOf(message) ?: return false
        if (msgType != 11) return false
        val sender = senderOf(message)
        val myId = currentUserId()
        return myId.isNullOrEmpty() || sender != myId
    }

    private fun currentUserId(): String? {
        val cls = CURRENT_USER_CLASS.toHostClassOrNull() ?: return null
        val me = runCatching {
            cls.getDeclaredField("ME").apply { isAccessible = true }.get(null)
        }.getOrNull() ?: runCatching {
            cls.methods.firstOrNull { it.name == "me" && it.parameterCount == 0 }?.invoke(null)
        }.getOrNull()
        return runCatching {
            me?.javaClass?.getMethod("getId")?.invoke(me) as? String
        }.getOrNull()
    }
}

/** 记录最近转换过的原始消息，撤回消息到达时按会话+seq/客户端 seq 找回原消息。 */
private object OriginalMessageCache {
    private const val MAX_ENTRIES = 4000

    private val cache = object : LinkedHashMap<String, Any>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun remember(message: Any) {
        val keys = keysOf(message)
        if (keys.isEmpty()) return
        for (key in keys) cache[key] = message
    }

    @Synchronized
    fun find(message: Any): Any? {
        for (key in keysOf(message)) {
            cache[key]?.let { return it }
        }
        return null
    }

    fun keysOf(message: Any): List<String> {
        val target = (value(message, "getTarget") as? String)
            ?: (value(message, "i") as? String) ?: ""
        val targetType = (value(message, "getTargetType") as? Int)
            ?: (value(message, "k") as? Int) ?: -1
        val keys = ArrayList<String>(2)
        val seq = (value(message, "getSeq") as? Long)
            ?: (value(message, "y") as? Long) ?: 0L
        if (seq > 0) keys.add("$target#$targetType#s$seq")
        val clientSeq = (value(message, "getClientSeq") as? Long)
            ?: (value(message, "f") as? Long) ?: 0L
        if (clientSeq > 0) keys.add("$target#$targetType#c$clientSeq")
        return keys
    }

    private fun value(message: Any, methodName: String): Any? =
        runCatching {
            message.javaClass.methods
                .firstOrNull { it.name == methodName && it.parameterCount == 0 }
                ?.invoke(message)
        }.getOrNull()
}


/** 记录本次会话中被成功还原的撤回消息，用于在对应气泡上贴“该消息已撤回”标签。 */
private object RestoredRecallTracker {
    private const val MAX_KEYS = 4000
    private val keys: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun mark(message: Any) {
        val list = OriginalMessageCache.keysOf(message)
        if (list.isEmpty()) return
        for (key in list) {
            if (keys.size >= MAX_KEYS) keys.clear()
            keys.add(key)
        }
    }

    fun isMarked(message: Any): Boolean {
        if (keys.isEmpty()) return false
        return OriginalMessageCache.keysOf(message).any { it in keys }
    }
}

/** 在 presenter 的气泡容器（FrameLayout）上叠加“该消息已撤回”小标签。 */
private object RecallBadge {
    private val badges = WeakHashMap<ViewGroup, TextView>()

    fun apply(presenter: Any?, message: Any?) {
        if (presenter == null) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            HookEnv.runOnUi { apply(presenter, message) }
            return
        }
        val container = resolveContainer(presenter) ?: return
        val marked = message != null && RestoredRecallTracker.isMarked(message)
        synchronized(badges) {
            val existing = badges[container]
            if (!marked) {
                if (existing != null) {
                    runCatching { container.removeView(existing) }
                    badges.remove(container)
                }
                return
            }
            if (existing != null) {
                if (existing.parent == container) return
                runCatching { container.removeView(existing) }
            }
            val badge = createBadge(container) ?: return
            runCatching { container.addView(badge, createLayoutParams(container)) }
                .onSuccess { badges[container] = badge }
        }
    }

    private fun resolveContainer(presenter: Any): ViewGroup? {
        for (name in listOf("z1", "C1")) {
            val view = runCatching {
                presenter.javaClass.methods.firstOrNull {
                    it.name == name && it.parameterCount == 0 &&
                        ViewGroup::class.java.isAssignableFrom(it.returnType)
                }?.invoke(presenter) as? ViewGroup
            }.getOrNull()
            if (view != null) return view
        }
        return runCatching { presenter.getFieldValueOrNull("b") as? ViewGroup }.getOrNull()
    }

    private fun createBadge(container: ViewGroup): TextView? {
        val context = container.context ?: return null
        val density = container.resources.displayMetrics.density
        val padH = (5f * density + 0.5f).toInt()
        val padV = (2f * density + 0.5f).toInt()
        return TextView(context).apply {
            text = RECALLED_TEXT
            textSize = 10f
            setTextColor(Color.WHITE)
            includeFontPadding = false
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 7f * density
                setColor(Color.parseColor("#99000000"))
            }
            isClickable = false
            isFocusable = false
            isLongClickable = false
        }
    }

    private fun createLayoutParams(container: ViewGroup): ViewGroup.LayoutParams {
        val density = container.resources.displayMetrics.density
        val margin = (4f * density + 0.5f).toInt()
        return when (container) {
            is FrameLayout -> FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                setMargins(margin, margin, margin, margin)
            }
            is LinearLayout -> LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.END or Gravity.BOTTOM
                setMargins(margin, margin, margin, margin)
            }
            else -> ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}
