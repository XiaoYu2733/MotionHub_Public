package com.haifeng.motionhub.core.hook.item.home

import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.config.Config
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.hook.hookBefore
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.callMethod
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.getFieldValueOrNull
import com.haifeng.motionhub.core.util.setFieldValue
import com.haifeng.motionhub.core.util.toHostClassOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** 辅助功能/主页/伪装粉丝数量：可自定义伪装主页的粉丝、关注、获赞数量。 */
@HookItem("辅助功能/主页/伪装粉丝数量")
class FakeProfileCountsItem : BaseSwitchFunctionHookItem() {
    override fun getTips(): String =
        "自定义个人主页的粉丝、关注、获赞，需要重启生效"

    override fun isEnabledByDefault(): Boolean = true
    override val hasSettingsPage: Boolean get() = true

    override var isEnabled: Boolean
        get() = super.isEnabled
        set(value) {
            super.isEnabled = value
            FakeProfileCountsManager.featureActive = value
        }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        FakeProfileCountsManager.featureActive = isEnabled
        FakeProfileCountsManager.install()
    }
}

object FakeProfileCountsConfig {
    private const val KEY_FANS = "fake_profile_fans"
    private const val KEY_FOLLOWING = "fake_profile_following"
    private const val KEY_LIKES = "fake_profile_likes"

    fun getFans(): String = Config.getString(KEY_FANS, "")
    fun setFans(value: String) = write(KEY_FANS, value)

    fun getFollowing(): String = Config.getString(KEY_FOLLOWING, "")
    fun setFollowing(value: String) = write(KEY_FOLLOWING, value)

    fun getLikes(): String = Config.getString(KEY_LIKES, "")
    fun setLikes(value: String) = write(KEY_LIKES, value)

    fun fansValue(): Int? = parseInt(getFans())
    fun followingValue(): Int? = parseInt(getFollowing())
    fun likesValue(): Long? = getLikes().trim().toLongOrNull()?.takeIf { it >= 0 }

    private fun parseInt(raw: String): Int? =
        raw.trim().toLongOrNull()?.takeIf { it >= 0 }
            ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

    private fun write(key: String, value: String) {
        Config.putString(key, value.filter(Char::isDigit))
        Config.flush()
    }
}

private object FakeProfileCountsManager {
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
            HookEnv.log("FakeProfileCounts: $presenterName not found")
            return
        }
        // 旧版 Ei()，新版 Li()：主页数据刷新时先改写 UserOwnerCount 中的粉丝/关注/获赞原始值
        val applyName = if (legacy) "Ei" else "Li"
        val applyCounts = presenter.findMethodOrNull {
            it.declaringClass == presenter && it.name == applyName && it.parameterCount == 0
        }
        applyCounts?.hookBefore { param ->
            if (!featureActive) return@hookBefore
            if (!isOwnProfile(param.thisObject)) return@hookBefore
            val fans = FakeProfileCountsConfig.fansValue()
            val following = FakeProfileCountsConfig.followingValue()
            val likes = FakeProfileCountsConfig.likesValue()
            if (fans == null && following == null && likes == null) return@hookBefore
            applyOwnerCounts(param.thisObject, fans, following, likes)
            if (logged.compareAndSet(false, true)) {
                MotionLog.i("fake profile counts: apply fans=$fans following=$following likes=$likes")
            }
        }
        // 旧版 Bi(int)，新版 Ji(int)：粉丝数刷新入口（我自己的主页 / 菜单刷新）
        val fansName = if (legacy) "Bi" else "Ji"
        val updateFans = presenter.findMethodOrNull {
            it.declaringClass == presenter && it.name == fansName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        updateFans?.hookBefore { param ->
            if (!featureActive) return@hookBefore
            if (!isOwnProfile(param.thisObject)) return@hookBefore
            val fake = FakeProfileCountsConfig.fansValue() ?: return@hookBefore
            param.args[0] = fake
            // 避免“新粉丝 +N”把伪装的粉丝数扣减，并隐藏新粉丝增量
            runCatching { param.thisObject?.setFieldValue("K", 0) }
        }
        // 旧版 Ci(int)，新版 Ki(int)：关注数刷新入口
        val followingName = if (legacy) "Ci" else "Ki"
        val updateFollowing = presenter.findMethodOrNull {
            it.declaringClass == presenter && it.name == followingName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        updateFollowing?.hookBefore { param ->
            if (!featureActive) return@hookBefore
            if (!isOwnProfile(param.thisObject)) return@hookBefore
            val fake = FakeProfileCountsConfig.followingValue() ?: return@hookBefore
            param.args[0] = fake
        }
        // 伪装值直接显示完整数字，避免再被缩写
        val formatFansName = if (legacy) "qi" else "yi"
        val formatFans = presenter.findMethodOrNull {
            it.declaringClass == presenter && it.name == formatFansName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType
        }
        formatFans?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            if (!isOwnProfile(param.thisObject)) return@hookAfter
            val value = param.args.getOrNull(0) as? Long ?: return@hookAfter
            val fakeValues = listOfNotNull(
                FakeProfileCountsConfig.fansValue()?.toLong(),
                FakeProfileCountsConfig.followingValue()?.toLong(),
                FakeProfileCountsConfig.likesValue()
            )
            if (value in fakeValues) param.result = value.toString()
        }
        val formatOtherName = if (legacy) "ri" else "zi"
        val formatOther = presenter.findMethodOrNull {
            it.declaringClass == presenter && it.name == formatOtherName &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType
        }
        formatOther?.hookAfter { param ->
            if (!featureActive) return@hookAfter
            if (!isOwnProfile(param.thisObject)) return@hookAfter
            val value = param.args.getOrNull(0) as? Long ?: return@hookAfter
            val fakeValues = listOfNotNull(
                FakeProfileCountsConfig.followingValue()?.toLong(),
                FakeProfileCountsConfig.likesValue()
            )
            if (value in fakeValues) param.result = value.toString()
        }
        HookEnv.log(
            "FakeProfileCounts: hooks installed ($presenterName apply=$applyName:${applyCounts != null}, " +
                "fans=$fansName:${updateFans != null}, following=$followingName:${updateFollowing != null}, " +
                "format=$formatFansName/${formatOtherName}:${formatFans != null && formatOther != null})"
        )
    }

    /** 仅作用于自己的主页，避免打开他人主页时也被替换成伪装数值。 */
    private fun isOwnProfile(presenter: Any?): Boolean {
        presenter ?: return false
        val param = runCatching { presenter.getFieldValueOrNull("b") }.getOrNull()
        val flag = runCatching { param?.getFieldValueOrNull("mIsMyProfile") as? Boolean }.getOrNull()
        if (flag == true) return true
        val user = runCatching { presenter.getFieldValueOrNull("c") }.getOrNull()
        val userId = runCatching { user?.getFieldValueOrNull("mId") as? String }.getOrNull()
            ?: runCatching { user?.callMethod("getId") as? String }.getOrNull()
        val myId = currentUserId()
        if (!userId.isNullOrEmpty() && !myId.isNullOrEmpty()) return userId == myId
        return flag ?: false
    }

    private fun currentUserId(): String? {
        val cls = "com.kwai.framework.model.user.QCurrentUser".toHostClassOrNull() ?: return null
        val me = runCatching {
            cls.getDeclaredField("ME").apply { isAccessible = true }.get(null)
        }.getOrNull() ?: runCatching {
            cls.methods.firstOrNull { it.name == "me" && it.parameterCount == 0 }?.invoke(null)
        }.getOrNull() ?: return null
        return runCatching {
            me.javaClass.getMethod("getId").invoke(me) as? String
        }.getOrNull()
    }

    private fun applyOwnerCounts(presenter: Any?, fans: Int?, following: Int?, likes: Long?) {
        val user = runCatching { presenter?.getFieldValueOrNull("c") }.getOrNull() ?: return
        val ownerCount = runCatching { user.getFieldValueOrNull("mOwnerCount") }.getOrNull() ?: return
        val cls = ownerCount.javaClass
        if (fans != null) {
            runCatching { cls.getField("mFan").apply { isAccessible = true }.setInt(ownerCount, fans) }
        }
        if (following != null) {
            runCatching { cls.getField("mFollow").apply { isAccessible = true }.setInt(ownerCount, following) }
        }
        if (likes != null) {
            runCatching { cls.getField("mTotalPhotoLike").apply { isAccessible = true }.setLong(ownerCount, likes) }
        }
    }
}
