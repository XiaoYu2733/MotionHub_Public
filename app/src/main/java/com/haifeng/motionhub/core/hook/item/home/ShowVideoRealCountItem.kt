package com.haifeng.motionhub.core.hook.item.home

import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.hook.hookBefore
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.callMethod
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.setFieldValue
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** 辅助功能/主页/显示视频真实数量：视频详情页点赞、评论、收藏、转发显示完整数字。 */
@HookItem("辅助功能/主页/显示视频真实数量")
class ShowVideoRealCountItem : BaseSwitchFunctionHookItem() {
    override fun isEnabledByDefault(): Boolean = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            VideoRealCountManager.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        VideoRealCountManager.featureActive = isEnabled
        VideoRealCountManager.install()
    }
}

private object VideoRealCountManager {
    private const val TEXT_UTILS_CLASS = "com.yxcorp.utility.TextUtils"
    private const val LEGACY_SHARE_COUNT_HELPER_CLASS = "wvd.a"
    private const val NEW_SHARE_COUNT_HELPER_CLASS = "mwd.a"
    private const val COMMENT_VIEW_MODEL_CLASS =
        "com.kwai.slide.play.detail.common.rightactionbar.comment.CommentViewModel"

    @Volatile
    var featureActive: Boolean = false

    private var installed = false
    private val logged = AtomicBoolean(false)

    fun install() {
        if (installed) return
        installed = true
        hookTextUtilsFormat()
        hookShareCountHelper()
        hookCommentCountCap()
    }

    /** 评论数超过 1000 时部分配置会显示 999+/9999+，这里关闭该上限以显示真实数字。 */
    private fun hookCommentCountCap() {
        val commentVm = COMMENT_VIEW_MODEL_CLASS.toHostClassOrNull() ?: return
        val setComment = commentVm.findMethodOrNull {
            it.declaringClass == commentVm &&
                it.name == "k" &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        setComment?.hookBefore { param ->
            if (!featureActive) return@hookBefore
            val config = runCatching { param.thisObject?.callMethod("f") }.getOrNull()
                ?: return@hookBefore
            runCatching { config.setFieldValue("z", false) }
        }
        HookEnv.log("VideoRealCount: CommentViewModel cap hook installed=${setComment != null}")
    }

    /** TextUtils.P(long, boolean)：详情页点赞/评论/收藏数量格式化入口。 */
    private fun hookTextUtilsFormat() {
        val textUtils = TEXT_UTILS_CLASS.toHostClassOrNull()
        if (textUtils == null) {
            HookEnv.log("VideoRealCount: $TEXT_UTILS_CLASS not found")
            return
        }
        val format = textUtils.findMethodOrNull {
            it.declaringClass == textUtils &&
                it.name == "P" &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (format == null) {
            HookEnv.log("VideoRealCount: TextUtils.P not found")
            return
        }
        format.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val value = param.args.getOrNull(0) as? Long ?: return@hookAfter
            param.result = value.toString()
            if (logged.compareAndSet(false, true)) {
                MotionLog.i("real video count: TextUtils.P hook active")
            }
        }
        HookEnv.log("VideoRealCount: TextUtils.P hook installed")
    }

    /** 旧版 wvd.a.a / 新版 mwd.a.a(int,int,int,QPhoto)：视频页转发数量文本入口。 */
    private fun hookShareCountHelper() {
        val helperName = if (HostVersion.isLegacy) LEGACY_SHARE_COUNT_HELPER_CLASS else NEW_SHARE_COUNT_HELPER_CLASS
        val helper = helperName.toHostClassOrNull()
        if (helper == null) {
            HookEnv.log("VideoRealCount: $helperName not found")
            return
        }
        val getShareText = helper.findMethodOrNull {
            it.declaringClass == helper &&
                it.name == "a" &&
                it.parameterCount == 4 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == Int::class.javaPrimitiveType
        }
        if (getShareText == null) {
            HookEnv.log("VideoRealCount: $helperName.a not found")
            return
        }
        getShareText.hookAfter { param ->
            if (!featureActive) return@hookAfter
            val original = param.result as? String ?: return@hookAfter
            // 非数字文本说明命中“分享”等占位文案，保持原样
            if (original.none { it.isDigit() }) return@hookAfter
            val type = param.args.getOrNull(0) as? Int ?: 0
            val mode = param.args.getOrNull(1) as? Int ?: 0
            val minThreshold = param.args.getOrNull(2) as? Int ?: 0
            val count = computeShareCount(type, mode, minThreshold, param.args.getOrNull(3))
                ?: return@hookAfter
            param.result = count.toString()
        }
        HookEnv.log("VideoRealCount: $helperName.a hook installed")
    }

    private fun computeShareCount(type: Int, mode: Int, minThreshold: Int, photo: Any?): Int? {
        photo ?: return null
        val cls = photo.javaClass
        fun num(name: String): Int =
            runCatching { cls.getMethod(name).invoke(photo) as? Int ?: 0 }.getOrDefault(0)

        val share = num("numberOfShare")
        val values = when (mode) {
            1 -> listOf(share, num("numberOfDownload"))
            2 -> listOf(share, num("numberOfDownload"), num("numberOfScreenshotCount"))
            3 -> listOf(
                share, num("numberOfDownload"), num("numberOfScreenshotCount"),
                num("numberOfRecToFriendCount")
            )
            4 -> listOf(
                share, num("numberOfDownload"), num("numberOfScreenshotCount"),
                num("numberOfPhotoForwardCount")
            )
            5 -> listOf(
                share, num("numberOfDownload"), num("numberOfScreenshotCount"),
                num("numberOfPhotoForwardCount"), num("numberOfRecToFriendCount")
            )
            6 -> listOf(num("numberOfPanelPressCount"), num("numberOfPanelHoldCount"))
            else -> listOf(share)
        }
        val count = values.maxOrNull() ?: 0
        if (type == 1 && (count < minThreshold || minThreshold == 0)) return null
        return count
    }
}
