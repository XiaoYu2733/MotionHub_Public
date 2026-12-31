package com.haifeng.motionhub.core.hook.item.spark

import android.app.Activity
import android.content.Context
import android.net.Uri
import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.SimpleActivityCallbacks
import com.haifeng.motionhub.core.config.Config
import com.haifeng.motionhub.core.dexkit.IMethodFinder
import com.haifeng.motionhub.core.dexkit.MethodFinder
import com.haifeng.motionhub.core.hook.annotation.HookItem
import com.haifeng.motionhub.core.hook.base.BaseSwitchFunctionHookItem
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.allFields
import com.haifeng.motionhub.core.util.allMethods
import com.haifeng.motionhub.core.util.findMethod
import com.haifeng.motionhub.core.util.toHostClass
import com.haifeng.motionhub.ui.ToastManager
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.luckypray.dexkit.query.matchers.AnnotationMatcher

/**
 * 自动续火花主功能。
 * 混淆方法通过 DexKit 按接口注解中的 URL 查找，并做当前版本兜底。
 */
@HookItem("辅助功能/聊天/每天打开快手自动续火")
class AutoSparkItem : BaseSwitchFunctionHookItem(), IMethodFinder {

    override fun getTips(): String =
        "每天打开快手后自动为已配置的好友/群聊续火花；火花已点亮自动跳过，切到后台继续执行"

    override fun isEnabledByDefault(): Boolean = true
    override val hasSettingsPage: Boolean get() = true

    override fun startFind(finder: MethodFinder) {
        if (!HostVersion.isSupported()) return
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        val friendClass = if (isLegacy) "aoj.c" else "mpj.c"
        val groupClass = if (isLegacy) "aoj.c" else "mpj.c"
        HostSparkApi.sparkFriendListMethod = findAnnotated(
            finder, "sparkFriendList", "/rest/im/wd/chat/spot/imprint/friend/list",
            friendClass, if (isLegacy) "G8" else "D8",
            Long::class.javaPrimitiveType!!,
        )
        HostSparkApi.allImprintMethod = findAnnotated(
            finder, "allImprintInfo", "/rest/im/wd/user/chat/all/imprint/info",
            if (isLegacy) "rzd.b" else "h0e.b", "c", List::class.java,
        )
        HostSparkApi.groupImprintMethod = findAnnotated(
            finder, "groupImprintInfo", "/rest/im/wd/group/info/extra",
            groupClass, if (isLegacy) "kb" else "ib",
            String::class.java,
        )
        HostSparkApi.groupImprintNoticeMethod = findAnnotated(
            finder, "groupImprintNotice", "/rest/im/wd/group/imprint/notice/dialog",
            groupClass, if (isLegacy) "Q9" else "O9",
            String::class.java,
        )
        HostSparkApi.interactiveSyncMethod = findAnnotated(
            finder, "interactiveAreaSync", "/rest/im/wd/user/session/interactiveArea/sync",
            groupClass, if (isLegacy) "z9" else "x9",
            String::class.java,
        )
    }

    private fun findAnnotated(
        finder: MethodFinder,
        key: String,
        url: String,
        fallbackClass: String,
        fallbackMethod: String,
        paramType: Class<*>,
    ): Method? {
        val found = runCatching {
            finder.findMethod(key) {
                matcher {
                    addAnnotation(AnnotationMatcher().usingStrings(url))
                }
            }
        }.getOrNull()
        if (found != null) return found
        HookEnv.log("DexKit miss $key($url), fallback to $fallbackClass.$fallbackMethod")
        return runCatching {
            fallbackClass.toHostClass().findMethod {
                it.name == fallbackMethod && it.parameterCount == 1 &&
                    (it.parameterTypes[0] == paramType || paramType.isAssignableFrom(it.parameterTypes[0]))
            }
        }.getOrNull()
    }

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) return
        HookEnv.hostApp.registerActivityLifecycleCallbacks(object : SimpleActivityCallbacks() {
            override fun onActivityResumed(activity: Activity) {
                if (!HostVersion.isSupported()) return
                if (activity.javaClass.name != LAUNCHER_ACTIVITY) return
                if (!isEnabled) return
                // 等快手登录态和私信 SDK 初始化完成后再在后台执行
                HookEnv.postDelayed(6_000) {
                    if (isEnabled && HostVersion.isSupported()) AutoSparkEngine.schedule(false)
                }
            }
        })
    }

    companion object {
        private const val LAUNCHER_ACTIVITY = "com.yxcorp.gifshow.HomeActivity"
    }
}

/**
 * 自动续火花执行引擎。
 *
 * 1. 每天首次打开快手后触发一次（按当前登录账号记录日期）。
 * 2. 读取配置的好友/群聊，先检查火花是否已点亮（imprintType==1 且 imprintStatus==0）：
 *    已点亮则跳过；未点亮则统一发送快手官方续火花表情（绝不发送文字提示）。
 * 3. 好友优先使用「续火花」面板/互动区/状态接口 actionUrl 内表情参数；缺失时使用
 *    学习到的缓存表情、群火花表情或宿主配置的官方表情兜底。
 * 4. 全程在后台线程执行，不依赖 Activity 生命周期，切到后台也会继续；完成后弹出 Toast。
 */
object AutoSparkEngine {
    private val running = AtomicBoolean(false)

    // 同一进程内自动触发失败后不因页面反复 resume 而重复发送；下次启动快手会重试
    @Volatile
    private var attemptedInProcess: String = ""

    fun schedule(force: Boolean = false) {
        val uid = HostSparkApi.currentUserId()
        if (uid == null) {
            MotionLog.w("auto spark: 未登录或获取当前用户失败")
            if (force) HookEnv.runOnUi { ToastManager.show("续火失败：未获取到当前登录账号") }
            return
        }
        val today = SparkConfig.today()
        val attemptKey = "$uid:$today"
        if (!force && SparkConfig.lastRunDate(uid) == today) {
            MotionLog.verbose("auto spark: 今日($today)已执行，跳过")
            return
        }
        if (!force && attemptedInProcess == attemptKey) {
            MotionLog.verbose("auto spark: 本进程今日($today)已尝试过，失败项将在下次启动快手时重试")
            return
        }
        if (!running.compareAndSet(false, true)) {
            MotionLog.verbose("auto spark: 正在执行中，跳过重复触发")
            if (force) HookEnv.runOnUi { ToastManager.show("续火正在执行中，请稍候") }
            return
        }
        if (!force) attemptedInProcess = attemptKey
        Thread({
            try {
                execute(uid, today)
            } catch (t: Throwable) {
                MotionLog.e("auto spark execute failed", t)
                HookEnv.runOnUi { ToastManager.show("续火失败：${t.message ?: "未知错误"}", autoDismissMillis = 3_500) }
            } finally {
                running.set(false)
            }
        }, "MotionHub-AutoSpark").start()
    }

    private fun execute(uid: String, today: String) {
        val friends = SparkConfig.getFriends()
        val groups = SparkConfig.getGroups()
        if (friends.isEmpty() && groups.isEmpty()) {
            MotionLog.verbose("auto spark: 未配置好友或群聊")
            SparkConfig.setLastRunDate(uid, today)
            Config.flush()
            return
        }
        val emojiCount = SparkConfig.getEmojiCount()
        MotionLog.verbose("auto spark start: uid=$uid friends=${friends.size} groups=${groups.size} emojiCount=$emojiCount")

        var friendSent = 0
        var groupSent = 0
        var hasFailure = false

        // 好友兜底表情：学习到的有效续火花表情 > 宿主配置里的官方表情
        var friendFallback: SparkEmotion? = SparkConfig.getFriendFallbackEmotion()
        fun learnFallback(emotion: SparkEmotion?, source: String) {
            if (emotion == null || emotion.packageId.isEmpty() || emotion.emotionId.isEmpty()) return
            if (friendFallback == emotion) return
            friendFallback = emotion
            SparkConfig.setFriendFallbackEmotion(emotion)
            MotionLog.verbose(
                "auto spark: 学习到好友续火花表情 ${emotion.packageId}/${emotion.emotionId}" +
                    " interaction=${emotion.interactionType} 来源=$source"
            )
        }

        // ---------- 好友 ----------
        if (friends.isNotEmpty()) {
            var panel: List<HostSparkApi.SparkPanelItem> = emptyList()
            val panelResult = runCatching { HostSparkApi.fetchSparkPanel(uid.toLong()) }
                .onFailure { MotionLog.e("fetch spark panel failed", it) }
            if (panelResult.isSuccess) {
                panel = panelResult.getOrDefault(emptyList())
                MotionLog.verbose("auto spark: 续火花面板返回 ${panel.size} 项")
            } else {
                MotionLog.w("auto spark: 获取续火花面板失败，将使用互动区/缓存表情")
            }

            val panelMap = HashMap<Long, HostSparkApi.SparkPanelItem>()
            for (item in panel) {
                panelMap[item.userId] = item
                val urls = listOfNotNull(item.actionUrl, item.imprintActionUrl).distinct()
                for (url in urls) {
                    val parsed = HostSparkApi.parseActionUrl(url)
                    val emotion = parsed?.emotion
                    if (emotion != null) {
                        MotionLog.verbose(
                            "auto spark: 面板 ${item.userName}(${item.userId}) actionUrl 表情=" +
                                "${emotion.packageId}/${emotion.emotionId} interaction=${emotion.interactionType} " +
                                "targetType=${parsed.targetType} scene=${parsed.scene}"
                        )
                        learnFallback(emotion, "续火花面板")
                        break
                    } else if (url == item.actionUrl) {
                        MotionLog.verbose("auto spark: 面板 ${item.userName}(${item.userId}) actionUrl 未解析出表情: ${url.take(240)}")
                    }
                }
            }

            val interactiveMap = runCatching {
                HostSparkApi.fetchInteractiveActions(friends.map { it.id })
            }.onFailure { MotionLog.e("fetch interactive area failed", it) }.getOrDefault(emptyMap())
            if (interactiveMap.isNotEmpty()) {
                MotionLog.verbose("auto spark: 互动区返回 ${interactiveMap.size} 个会话")
                for (actions in interactiveMap.values) {
                    for (action in actions) {
                        action.actionUrl?.let { url ->
                            HostSparkApi.parseActionUrl(url)?.emotion?.let { learnFallback(it, "互动区") }
                        }
                        action.text?.values?.forEach { value ->
                            val text = value?.toString()
                            val emotion = HostSparkApi.parseEmotionJson(text)
                                ?: HostSparkApi.parseEmotionFromText(text)
                            learnFallback(emotion, "互动区文本")
                        }
                    }
                }
            }

            // 还没有任何缓存/学习到表情时，尝试用群火花表情或宿主配置的官方表情兜底
            if (friendFallback == null && groups.isNotEmpty()) {
                val groupEmotion = runCatching { HostSparkApi.fetchGroupEmotion(groups.first().id) }.getOrNull()
                if (groupEmotion != null && groupEmotion.packageId.isNotEmpty() && groupEmotion.emotionId.isNotEmpty()) {
                    friendFallback = groupEmotion
                    SparkConfig.setGroupFallbackEmotion(groupEmotion)
                    MotionLog.verbose(
                        "auto spark: 使用群火花表情作为好友兜底 ${groupEmotion.packageId}/${groupEmotion.emotionId}"
                    )
                }
            }
            if (friendFallback == null) {
                friendFallback = SparkConfig.getGroupFallbackEmotion()
            }
            if (friendFallback == null) {
                friendFallback = HostSparkApi.loadHostSparkEmotion()?.also {
                    SparkConfig.setFriendFallbackEmotion(it)
                    MotionLog.verbose("auto spark: 兜底表情来自宿主配置 ${it.packageId}/${it.emotionId}")
                }
            } else {
                MotionLog.verbose("auto spark: 好友兜底表情 ${friendFallback?.packageId}/${friendFallback?.emotionId}")
            }

            val ids = friends.mapNotNull { it.id.toLongOrNull() }
            val stateResult = runCatching { HostSparkApi.checkFriendsLit(ids) }
                .onFailure { MotionLog.e("check friends spark status failed", it) }
            val stateMap = stateResult.getOrNull()
            if (stateMap == null) {
                hasFailure = true
                MotionLog.w("auto spark: 好友火花状态检查失败，本次跳过好友续火以便下次重试")
            } else {
                for (friend in friends) {
                    val idLong = friend.id.toLongOrNull()
                    if (idLong == null) {
                        hasFailure = true
                        MotionLog.w("auto spark: 好友ID无效 ${friend.id}")
                        continue
                    }
                    val st = stateMap[idLong]
                    MotionLog.verbose("auto spark: 好友 ${friend.name}(${friend.id}) 状态=${st?.imprintStatus} 已点亮=${st?.lit} 状态接口action=${st?.actionUrl?.take(220)}")
                    if (st?.lit == true) {
                        MotionLog.verbose("auto spark: 好友 ${friend.name}(${friend.id}) 火花已点亮，跳过")
                        continue
                    }

                    val panelItem = panelMap[idLong]
                    val actions = interactiveMap[friend.id].orEmpty()
                    if (actions.isNotEmpty()) {
                        MotionLog.verbose(
                            "auto spark: 好友 ${friend.name}(${friend.id}) 互动区: " +
                                actions.joinToString("; ") { "type=${it.type} text=${it.text} action=${it.actionUrl?.take(180)}" }
                        )
                    }
                    val candidates = buildList {
                        panelItem?.actionUrl?.let(::add)
                        panelItem?.imprintActionUrl?.let(::add)
                        actions.forEach { action -> action.actionUrl?.let(::add) }
                        st?.actionUrl?.let(::add)
                    }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

                    var sent = false
                    var reason = ""

                    // 1) 从 actionUrl 中解析官方续火花表情参数，静默发送快手表情消息
                    var chosenEmotion: SparkEmotion? = null
                    var chosenParsed: HostSparkApi.ParsedAction? = null
                    var chosenUrl: String? = null
                    for (url in candidates) {
                        val parsed = HostSparkApi.parseActionUrl(url)
                        if (parsed?.emotion != null) {
                            chosenEmotion = parsed.emotion
                            chosenParsed = parsed
                            chosenUrl = url
                            break
                        }
                    }
                    if (chosenEmotion != null && chosenParsed != null) {
                        MotionLog.verbose(
                            "auto spark: 好友 ${friend.name}(${friend.id}) 使用actionUrl表情 " +
                                "${chosenEmotion.packageId}/${chosenEmotion.emotionId} interaction=${chosenEmotion.interactionType} " +
                                "targetType=${chosenParsed.targetType} scene=${chosenParsed.scene} url=${chosenUrl?.take(200)}"
                        )
                        sent = sendEmotionBatch(
                            chosenParsed.targetType,
                            friend.id,
                            chosenEmotion,
                            chosenParsed.scene,
                            emojiCount,
                        )
                        if (sent) {
                            learnFallback(chosenEmotion, "actionUrl")
                        } else {
                            reason = "表情消息发送失败"
                        }
                    }

                    // 2) 没有可用 actionUrl 表情或发送失败时，统一使用兜底快手表情
                    if (!sent) {
                        val emotion = friendFallback
                        if (emotion != null) {
                            MotionLog.verbose(
                                "auto spark: 好友 ${friend.name}(${friend.id}) 使用兜底表情 " +
                                    "${emotion.packageId}/${emotion.emotionId} interaction=${emotion.interactionType}"
                            )
                            sent = sendEmotionBatch(0, friend.id, emotion, 0, emojiCount)
                            if (!sent && reason.isEmpty()) reason = "兜底表情发送失败"
                        } else if (reason.isEmpty()) {
                            reason = "缺少可用的续火花表情参数"
                        }
                    }

                    if (sent) {
                        friendSent++
                        MotionLog.verbose("auto spark: 已向好友 ${friend.name}(${friend.id}) 发送续火花表情")
                    } else {
                        hasFailure = true
                        MotionLog.w("auto spark: 向好友 ${friend.name}(${friend.id}) 发送续火花失败：$reason")
                    }
                    sleepBetween()
                }
            }
        }

        // ---------- 群聊 ----------
        for (group in groups) {
            val litCheck = runCatching { HostSparkApi.checkGroupLit(group.id) }
                .onFailure { MotionLog.e("check group spark status failed: ${group.id}", it) }
            if (litCheck.isFailure) {
                hasFailure = true
                MotionLog.w("auto spark: 群 ${group.name}(${group.id}) 火花状态检查失败，跳过")
                continue
            }
            if (litCheck.getOrDefault(false)) {
                MotionLog.verbose("auto spark: 群 ${group.name}(${group.id}) 火花已点亮，跳过")
                continue
            }
            val emotionResult = runCatching { HostSparkApi.fetchGroupEmotion(group.id) }
                .onFailure { MotionLog.e("fetch group emotion failed: ${group.id}", it) }
            val emotion = emotionResult.getOrNull()?.takeIf { it.packageId.isNotEmpty() && it.emotionId.isNotEmpty() }
                ?: SparkConfig.getGroupFallbackEmotion()
            if (emotion == null) {
                hasFailure = true
                MotionLog.w("auto spark: 群 ${group.name}(${group.id}) 未获取到续火花表情参数")
                continue
            }
            if (sendEmotionBatch(4, group.id, emotion, 0, emojiCount)) {
                groupSent++
                SparkConfig.setGroupFallbackEmotion(emotion)
                MotionLog.verbose("auto spark: 已向群 ${group.name}(${group.id}) 发送续火花")
            } else {
                hasFailure = true
                MotionLog.w("auto spark: 向群 ${group.name}(${group.id}) 发送续火花失败")
            }
            sleepBetween()
        }

        // 只有全部目标都处理成功才记录今日已执行；存在失败时下次打开会重试
        if (!hasFailure) {
            SparkConfig.setLastRunDate(uid, today)
            MotionLog.verbose("auto spark: 今日($today)任务全部完成，已记录")
        } else {
            MotionLog.w("auto spark: 本次存在失败项，不标记今日已完成，下次打开将重试")
        }
        Config.flush()

        val message = "续火完成 共${friendSent}个好友，${groupSent}个群"
        MotionLog.i(message)
        if (SparkConfig.isToastEnabled()) {
            HookEnv.runOnUi { ToastManager.show(message, autoDismissMillis = 4_000) }
        }
    }

    private fun sendEmotionBatch(
        targetType: Int,
        targetId: String,
        emotion: SparkEmotion,
        scene: Int,
        count: Int,
    ): Boolean {
        val total = count.coerceIn(1, 99)
        var sentAny = false
        for (i in 1..total) {
            val ok = HostSparkApi.sendEmotionMessage(targetType, targetId, emotion, scene)
            if (!ok) {
                MotionLog.w("auto spark: 表情批量发送失败 ${i}/${total} target=$targetId")
                break
            }
            sentAny = true
            if (i < total) runCatching { Thread.sleep(400) }
        }
        if (total > 1) {
            MotionLog.verbose("auto spark: 批量表情发送结束 target=$targetId count=$total sentAny=$sentAny")
        }
        return sentAny
    }

    private fun sleepBetween() {
        runCatching { Thread.sleep(900) }
    }
}

/**
 * 快手自动续火花的宿主 API 桥。
 *
 * 关键混淆方法由 DexKit 在首次适配时查找并缓存（见 AutoSpark 的 startFind），
 * 其余接口类型/字段（UserImprintInfo、EmotionMsgParam、SendMessageParams 等）为未混淆类，
 * 通过反射访问；服务调用统一通过 vbn.b 服务定位器。
 */
object HostSparkApi {
    private const val SERVICE_SPARK = 1718379129
    private const val SERVICE_CHAT_TARGET = 722478981

    // 由 DexKit 查找后注入
    @Volatile var sparkFriendListMethod: Method? = null
    @Volatile var allImprintMethod: Method? = null
    @Volatile var groupImprintMethod: Method? = null
    @Volatile var groupImprintNoticeMethod: Method? = null
    @Volatile var interactiveSyncMethod: Method? = null

    data class SparkPanelItem(
        val userId: Long,
        val userName: String,
        val actionUrl: String?,
        val imprintActionUrl: String? = null,
    )

    data class FriendSparkInfo(
        val lit: Boolean,
        val actionUrl: String?,
        val imprintStatus: String?,
        val extraInfo: Map<*, *>?,
    )

    data class ParsedAction(
        val targetType: Int,
        val targetId: String,
        val messageType: Int,
        val scene: Int,
        val emotion: SparkEmotion?,
    )

    data class InteractiveAction(
        val type: String?,
        val actionUrl: String?,
        val text: Map<*, *>?,
        val summary: Map<*, *>?,
    )

    fun currentUserId(): String? {
        return runCatching {
            val cls = loadClass("com.kwai.framework.model.user.QCurrentUser")
            val user = runCatching {
                val meMethod = cls.methods.firstOrNull { it.name == "me" && it.parameterCount == 0 }
                meMethod?.invoke(null)
            }.getOrNull() ?: runCatching {
                cls.getDeclaredField("ME").apply { isAccessible = true }.get(null)
            }.getOrNull()
            user ?: return@runCatching null
            val id = runCatching { user.javaClass.getMethod("getId").invoke(user) as? String }.getOrNull()
                ?: field(user, "mId") as? String
            id?.takeIf { it.isNotBlank() && it != "0" }
        }.getOrNull()
    }

    /**
     * 检查好友火花是否已经点亮，并顺带取出状态接口里返回的 actionUrl：
     * imprintType==1 且 extraInfo.imprintStatus == "0" 视为已点亮。
     */
    fun checkFriendsLit(userIds: List<Long>): Map<Long, FriendSparkInfo> {
        if (userIds.isEmpty()) return emptyMap()
        val method = allImprintMethod ?: throw IllegalStateException("allImprintMethod 未初始化")
        val service = service(SERVICE_CHAT_TARGET)
        val observable = method.invoke(service, userIds) ?: throw IllegalStateException("all imprint 返回空")
        val first = rxBlockingFirst(observable)
        val response = unwrapResponseData(unwrapGan(first))
        MotionLog.verbose("imprint info raw: ${toJson(response)?.take(3500)}")
        val userInfoList = prop(response, "userInfoList") as? List<*> ?: return emptyMap()
        val result = HashMap<Long, FriendSparkInfo>()
        for (item in userInfoList) {
            if (item == null) continue
            val uid = (prop(item, "userId") as? Number)?.toLong() ?: continue
            val list = prop(item, "userImprintList") as? List<*>
            var lit = false
            var actionUrl: String? = null
            var status: String? = null
            var extraInfo: Map<*, *>? = null
            list?.forEach { imprint ->
                if (imprint == null) return@forEach
                val type = (prop(imprint, "imprintType") as? Number)?.toInt() ?: return@forEach
                if (type != 1) return@forEach
                val extra = prop(imprint, "extraInfo") as? Map<*, *>
                val st = extra?.get("imprintStatus")?.toString()
                val url = (prop(imprint, "actionUrl") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: listOf("actionUrl", "jumpUrl", "url").firstNotNullOfOrNull { key ->
                        (extra?.get(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    }
                if (url != null && actionUrl == null) actionUrl = url
                if (st == "0") {
                    lit = true
                    status = st
                    extraInfo = extra
                    if (url != null) actionUrl = url
                } else if (status == null) {
                    status = st
                    extraInfo = extra
                }
            }
            result[uid] = FriendSparkInfo(lit, actionUrl, status, extraInfo)
        }
        if (result.isNotEmpty()) {
            MotionLog.verbose(
                "imprint info parsed: " + result.entries.joinToString("; ") {
                    "${it.key}:lit=${it.value.lit},status=${it.value.imprintStatus},action=${it.value.actionUrl?.take(200)},extra=${it.value.extraInfo}"
                }
            )
        }
        return result
    }

    /** 获取「续火花」面板好友列表（服务端会返回需要续火花的好友与对应的 actionUrl） */
    fun fetchSparkPanel(currentUid: Long): List<SparkPanelItem> {
        val method = sparkFriendListMethod ?: throw IllegalStateException("sparkFriendListMethod 未初始化")
        val service = service(SERVICE_SPARK)
        val observable = method.invoke(service, currentUid) ?: throw IllegalStateException("spark panel 返回空")
        val first = rxBlockingFirst(observable)
        val wrapper = unwrapGan(first)
        MotionLog.verbose(
            "spark panel raw: success=${prop(wrapper, "success")} result=${prop(wrapper, "result")} " +
                "json=${toJson(wrapper)?.take(3500)}"
        )
        val data = prop(wrapper, "data")
        val list = prop(data, "list") as? List<*> ?: return emptyList()
        val out = ArrayList<SparkPanelItem>(list.size)
        for (item in list) {
            if (item == null) continue
            val uid = (prop(item, "userId") as? Number)?.toLong() ?: continue
            val name = prop(item, "userName") as? String ?: ""
            val buttonInfo = prop(item, "buttonInfo")
            val actionUrl = (prop(buttonInfo, "actionUrl") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val imprintInfo = prop(item, "imprintInfo")
            val imprintUrl = (prop(imprintInfo, "actionUrl") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            out += SparkPanelItem(uid, name, actionUrl, imprintUrl)
        }
        if (out.isNotEmpty()) {
            MotionLog.verbose(
                "spark panel items: " + out.joinToString("; ") {
                    "${it.userId}(${it.userName}):button=${it.actionUrl?.take(180)},imprint=${it.imprintActionUrl?.take(180)}"
                }
            )
        }
        return out
    }

    /**
     * 读取单聊会话互动区（如「和她一起续火花」快捷提示）：
     * /rest/im/wd/user/session/interactiveArea/sync，入参为 IMChatTarget 列表 JSON。
     */
    fun fetchInteractiveActions(friendIds: List<String>): Map<String, List<InteractiveAction>> {
        if (friendIds.isEmpty()) return emptyMap()
        val method = interactiveSyncMethod ?: return emptyMap()
        val service = service(SERVICE_SPARK)
        val request = JSONArray().apply {
            friendIds.forEach { id ->
                put(JSONObject().put("targetId", id).put("targetType", 0))
            }
        }.toString()
        val observable = method.invoke(service, request) ?: return emptyMap()
        val first = rxBlockingFirst(observable)
        val data = unwrapResponseData(unwrapGan(first))
        MotionLog.verbose("interactive area raw: ${toJson(data)?.take(3500)}")
        val infoList = prop(data, "infoList") as? List<*> ?: return emptyMap()
        val out = HashMap<String, List<InteractiveAction>>()
        for (info in infoList) {
            if (info == null) continue
            val targetId = (prop(info, "targetId") as? String)?.trim().orEmpty()
            val itemList = prop(info, "itemList") as? List<*> ?: continue
            val actions = ArrayList<InteractiveAction>(itemList.size)
            for (item in itemList) {
                if (item == null) continue
                val type = prop(item, "type") as? String
                val actionUrl = (prop(item, "actionUrl") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val text = prop(item, "text") as? Map<*, *>
                val summary = prop(item, "summary") as? Map<*, *>
                actions += InteractiveAction(type, actionUrl, text, summary)
                MotionLog.verbose("interactive action: target=$targetId type=$type text=$text action=${actionUrl?.take(240)}")
            }
            if (targetId.isNotEmpty()) out[targetId] = actions
        }
        return out
    }

    /**
     * 读取宿主配置里的官方续火花/火花表情参数，仅在所有续火花 actionUrl/缓存都没有表情参数时兜底。
     */
    fun loadHostSparkEmotion(): SparkEmotion? {
        if (!HostVersion.isSupported()) return null
        val configClassName =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "jxd.o" else "zxd.q"
        runCatching {
            val hostClass = loadClass(configClassName)
            val method = hostClass.methods.firstOrNull {
                it.name == "b" && it.parameterCount == 0 && it.returnType != Void.TYPE
            } ?: return@runCatching
            val config = method.invoke(null) ?: return@runCatching
            val pkg = (prop(config, "packageId") as? String)?.trim().orEmpty()
            val eid = (prop(config, "emotionId") as? String)?.trim().orEmpty()
            MotionLog.verbose("host spark emotion config: packageId=$pkg emotionId=$eid")
            if (pkg.isNotEmpty() && eid.isNotEmpty()) {
                return buildHostEmotion(pkg, eid)
            }
        }.onFailure { MotionLog.w("loadHostSparkEmotion $configClassName.b failed: ${it.message}") }

        return runCatching {
            val switchClass = loadClass("com.kwai.sdk.switchconfig.a")
            val eMethod = switchClass.methods.firstOrNull { it.name == "E" && it.parameterCount == 0 } ?: return@runCatching null
            val config = loadClass("com.kwai.social.startup.reminder.model.ImprintReviveCardSendEmotionConfig")
            val holder = eMethod.invoke(null) ?: return@runCatching null
            val getValue = holder.javaClass.methods.firstOrNull {
                it.name == "getValue" && it.parameterCount == 3 &&
                    it.parameterTypes[0] == String::class.java &&
                    (it.parameterTypes[1].name == "java.lang.Class" ||
                        it.parameterTypes[1].name == "java.lang.reflect.Type")
            } ?: return@runCatching null
            val value = getValue.invoke(holder, "imprintReviveCardSendEmotionConfig", config, 0) ?: return@runCatching null
            val pkg = (prop(value, "packageId") as? String)?.trim().orEmpty()
            val eid = (prop(value, "emotionId") as? String)?.trim().orEmpty()
            MotionLog.verbose("switchconfig spark emotion: packageId=$pkg emotionId=$eid")
            if (pkg.isNotEmpty() && eid.isNotEmpty()) buildHostEmotion(pkg, eid) else null
        }.onFailure { MotionLog.w("loadHostSparkEmotion switchconfig failed: ${it.message}") }.getOrNull()
    }

    private fun buildHostEmotion(packageId: String, emotionId: String): SparkEmotion {
        var interactionType = 0
        runCatching {
            val sdk = loadClass("com.kwai.emotionsdk.g").getMethod("D").invoke(null)
            val fetch = sdk?.javaClass?.methods?.firstOrNull {
                it.name == "y" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == String::class.java && it.parameterTypes[1] == String::class.java
            }
            val observable = fetch?.invoke(sdk, packageId, emotionId) ?: return@runCatching
            val info = rxBlockingFirst(observable, 8L) ?: return@runCatching
            val type = (prop(info, "mPackageType") as? Number)?.toInt() ?: 0
            val bizType = (prop(info, "mBizType") as? Number)?.toInt() ?: 0
            val id = prop(info, "mId") as? String
            val pkg = prop(info, "mEmotionPackageId") as? String
            MotionLog.verbose("emotionInfo resolved: id=$id pkg=$pkg mPackageType=$type mBizType=$bizType")
            interactionType = type
        }.onFailure { MotionLog.w("resolve emotionInfo failed: ${it.message}") }
        return SparkEmotion(packageId, emotionId, interactionType)
    }

    fun isSendActionUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("immessage/sendmessage")) return true
        return runCatching {
            val uri = Uri.parse(url)
            val hasMessageType = uri.getQueryParameter("messageType") != null
            val hasTarget = uri.getQueryParameter("targetId") != null
            val hasData = uri.getQueryParameter("data") != null || uri.getQueryParameter("emotionInfo") != null
            hasMessageType && hasTarget && hasData
        }.getOrDefault(false)
    }

    /** 群火花是否已经点亮 */
    fun checkGroupLit(groupId: String): Boolean {
        val method = groupImprintMethod ?: throw IllegalStateException("groupImprintMethod 未初始化")
        val service = service(SERVICE_SPARK)
        val observable = method.invoke(service, groupId) ?: throw IllegalStateException("group imprint 返回空")
        val first = rxBlockingFirst(observable)
        val data = unwrapResponseData(unwrapGan(first))
        val customList = prop(data, "customItemList") as? List<*> ?: return false
        val groupItem = customList.firstOrNull { item ->
            item != null && (prop(item, "groupId") as? String) == groupId
        } ?: customList.firstOrNull { it != null }
        val imprintList = prop(groupItem, "groupImprintList") as? List<*> ?: return false
        return isSparkLit(imprintList)
    }

    /** 获取群火花续火花所需的官方表情参数 */
    fun fetchGroupEmotion(groupId: String): SparkEmotion? {
        val method = groupImprintNoticeMethod ?: return null
        val service = service(SERVICE_SPARK)
        val observable = method.invoke(service, groupId) ?: return null
        val first = rxBlockingFirst(observable)
        val data = unwrapResponseData(unwrapGan(first)) ?: return null
        val emotion = prop(data, "emotion") ?: return null
        val packageId = prop(emotion, "packageId") as? String ?: return null
        val emotionId = prop(emotion, "emotionId") as? String ?: return null
        val interactionType = (prop(emotion, "interactionType") as? Number)?.toInt() ?: 0
        if (packageId.isEmpty() || emotionId.isEmpty()) return null
        return SparkEmotion(packageId, emotionId, interactionType)
    }

    /** 解析续火花 actionUrl 中的发送表情参数 */
    fun parseActionUrl(url: String): ParsedAction? {
        return runCatching {
            val trimmed = url.trim()
            val uri = Uri.parse(trimmed)
            fun param(name: String): String? =
                uri.getQueryParameter(name)
                    ?: uri.getQueryParameter(name.lowercase())
                    ?: uri.getQueryParameter(name.replaceFirstChar { it.uppercase() })

            val targetType = param("targetType")?.toIntOrNull() ?: 0
            val targetId = param("targetId")?.trim().orEmpty()
            val messageType = param("messageType")?.toIntOrNull() ?: -1
            val scene = param("scene")?.toIntOrNull() ?: 0

            var emotion: SparkEmotion? = null
            val textCandidates = listOfNotNull(
                param("data"),
                param("emotionInfo"),
                param("emotion"),
                param("extend"),
                param("params"),
                uri.getQueryParameter("data"),
                uri.getQueryParameter("emotionInfo"),
            )
            for (candidate in textCandidates) {
                if (emotion != null) break
                if (candidate.isBlank()) continue
                emotion = parseEmotionValue(candidate)
            }
            if (emotion == null) {
                val queryNames = runCatching { uri.queryParameterNames }.getOrNull().orEmpty()
                for (name in queryNames) {
                    if (emotion != null) break
                    val value = uri.getQueryParameter(name) ?: continue
                    if (value.isBlank()) continue
                    emotion = parseEmotionValue(value)
                }
            }
            if (emotion == null) {
                val pkg = param("packageId") ?: param("emotionPackageId")
                val eid = param("emotionId")
                if (!pkg.isNullOrBlank() && !eid.isNullOrBlank()) {
                    emotion = SparkEmotion(pkg, eid, param("interactionType")?.toIntOrNull() ?: 0)
                }
            }
            if (emotion == null) {
                val decoded = runCatching { Uri.decode(trimmed) }.getOrDefault(trimmed)
                emotion = parseEmotionFromText(decoded)
            }
            if (targetId.isBlank() && emotion == null) return@runCatching null
            ParsedAction(targetType, targetId, messageType, scene, emotion)
        }.getOrNull()
    }

    private fun parseEmotionValue(value: String): SparkEmotion? {
        parseEmotionJson(value)?.let { return it }
        parseEmotionFromText(value)?.let { return it }
        // 部分 actionUrl 参数是 Base64 编码的 JSON
        val decoded = runCatching { Uri.decode(value) }.getOrDefault(value)
        parseEmotionJson(decoded)?.let { return it }
        parseEmotionFromText(decoded)?.let { return it }
        return runCatching {
            val bytes = android.util.Base64.decode(decoded, android.util.Base64.DEFAULT)
            val text = String(bytes, Charsets.UTF_8)
            parseEmotionJson(text) ?: parseEmotionFromText(text)
        }.getOrNull()
    }

    fun parseEmotionJson(json: String?): SparkEmotion? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            var text = json.trim()
            if (!text.startsWith("{")) {
                val start = text.indexOf('{')
                val end = text.lastIndexOf('}')
                if (start < 0 || end <= start) return@runCatching null
                text = text.substring(start, end + 1)
            }
            val obj = JSONObject(text)
            val inner = obj.optJSONObject("emotionInfo")
                ?: obj.optJSONObject("emotion")
                ?: obj.optJSONObject("extend")
                ?: obj
            val pkg = inner.optString("packageId")
                .ifEmpty { inner.optString("emotionPackageId") }
                .ifEmpty { inner.optString("mEmotionPackageId") }
            val eid = inner.optString("emotionId")
                .ifEmpty { inner.optString("id") }
                .ifEmpty { inner.optString("mId") }
            if (pkg.isEmpty() || eid.isEmpty()) return@runCatching null
            val type = when {
                inner.has("interactionType") -> inner.optInt("interactionType", 0)
                inner.has("mPackageType") -> inner.optInt("mPackageType", 0)
                else -> obj.optInt("interactionType", 0)
            }
            SparkEmotion(pkg, eid, type)
        }.getOrNull()
    }

    /** 从非标准 JSON 文本 / URL 字符串中正则提取表情参数 */
    fun parseEmotionFromText(text: String?): SparkEmotion? {
        if (text.isNullOrBlank()) return null
        parseEmotionJson(text)?.let { return it }
        return runCatching {
            val decoded = runCatching { Uri.decode(text) }.getOrDefault(text)
            val pkgRegex = Regex("(?i)\"?(?:packageId|emotionPackageId|mEmotionPackageId)\"?\\s*[:=]\\s*\"?([A-Za-z0-9_\\-]+)")
            val eidRegex = Regex("(?i)\"?(?:emotionId)\"?\\s*[:=]\\s*\"?([A-Za-z0-9_\\-]+)")
            val pkg = pkgRegex.find(decoded)?.groupValues?.getOrNull(1)
            val eid = eidRegex.find(decoded)?.groupValues?.getOrNull(1)
            if (pkg.isNullOrEmpty() || eid.isNullOrEmpty()) return@runCatching null
            val type = Regex("(?i)\"?(?:interactionType)\"?\\s*[:=]\\s*\"?(-?\\d+)")
                .find(decoded)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            SparkEmotion(pkg, eid, type)
        }.getOrNull()
    }

    /** 读取当前账号好友列表（用于模块设置页勾选好友） */
    fun loadMyFriends(): List<SparkTarget> {
        if (!HostVersion.isSupported()) return emptyList()
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        // 1. 先读宿主好友本地缓存（即时返回）
        val managerClassName = if (isLegacy) "qzd.e" else "g0e.e"
        val manager = runCatching {
            loadClass(managerClassName).getDeclaredField("a").apply { isAccessible = true }.get(null)
        }.getOrNull()
        if (manager != null) {
            val cached = runCatching {
                val m = manager.javaClass.methods.firstOrNull { it.name == "c" && it.parameterCount == 0 }
                    ?: return@runCatching null
                val obs = m.invoke(manager) ?: return@runCatching null
                rxBlockingFirst(obs, 5L) as? List<*>
            }.getOrNull()
            parseFollowUsers(cached).takeIf { it.isNotEmpty() }?.let { return it }

            // 2. 通过宿主 FriendUserManager 拉取/合并好友列表
            val sourceClass = runCatching { loadClass("com.kwai.user.base.friend.user.RequestFollowSource") }.getOrNull()
            val source = runCatching { sourceClass?.getField("SELECT_IM_FRIENDS")?.get(null) }.getOrNull()
                ?: runCatching { sourceClass?.enumConstants?.firstOrNull() }.getOrNull()
            if (source != null) {
                val fetched = runCatching {
                    val m = manager.javaClass.methods.firstOrNull {
                        it.name == "g" && it.parameterCount == 3 &&
                            it.parameterTypes[0] == Boolean::class.javaPrimitiveType
                    } ?: return@runCatching null
                    val obs = m.invoke(manager, false, source, "MotionHub") ?: return@runCatching null
                    rxBlockingFirst(obs, 25L) as? List<*>
                }.onFailure { MotionLog.e("loadMyFriends from manager failed", it) }.getOrNull()
                parseFollowUsers(fetched).takeIf { it.isNotEmpty() }?.let { return it }
            }
        }

        // 3. 兜底：直接调用 /rest/n/message/fols/v2 接口
        return runCatching {
            val service = service(SERVICE_CHAT_TARGET)
            val method = service.javaClass.methods.firstOrNull {
                it.name == "g" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return@runCatching emptyList()
            val traceClass = if (isLegacy) "e49.b" else "b59.b"
            val trace = runCatching {
                loadClass(traceClass).getMethod("c", String::class.java).invoke(null, "MotionHub")
            }.getOrNull()
            val obs = method.invoke(service, "", trace) ?: return@runCatching emptyList()
            val response = unwrapGan(rxBlockingFirst(obs, 20L))
            val users = prop(response, "mUsers") as? List<*>
            parseFollowUsers(users)
        }.onFailure { MotionLog.e("loadMyFriends fallback failed", it) }.getOrDefault(emptyList())
    }

    private fun parseFollowUsers(list: List<*>?): List<SparkTarget> {
        list ?: return emptyList()
        val out = ArrayList<SparkTarget>(list.size)
        for (item in list) {
            if (item == null) continue
            val id = (prop(item, "mId") as? String)?.trim().orEmpty()
            if (id.isEmpty() || id == "0") continue
            val remark = (prop(item, "mRemarkName") as? String)?.trim().orEmpty()
            val name = (prop(item, "mName") as? String)?.trim().orEmpty()
            val display = remark.ifEmpty { name }.ifEmpty { id }
            out += SparkTarget(id, display)
        }
        return out.distinctBy { it.id }
    }

    /** 读取当前账号的群聊列表（用于模块设置页勾选群聊） */
    fun loadMyGroups(): List<SparkTarget> {
        if (!HostVersion.isSupported()) return emptyList()
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        val serviceHolderClass = if (isLegacy) "ynj.f3" else "kpj.j3"
        val methodNames = if (isLegacy) listOf("ta", "ua") else listOf("xa", "ya")
        return runCatching {
            val holder = loadClass(serviceHolderClass)
            val getGroupService = holder.methods.firstOrNull { it.name == "d" && it.parameterCount == 0 }
                ?: return@runCatching emptyList()
            val groupService = getGroupService.invoke(null) ?: return@runCatching emptyList()
            val boolType = Boolean::class.javaPrimitiveType!!
            val candidates = ArrayList<Pair<String, Array<Any?>>>()
            for (name in methodNames) {
                candidates += name to emptyArray<Any?>()
                candidates += name to arrayOf<Any?>(true)
                candidates += name to arrayOf<Any?>(false)
            }
            for ((name, args) in candidates) {
                val list = runCatching {
                    val m = groupService.javaClass.methods.firstOrNull {
                        it.name == name && it.parameterCount == args.size &&
                            (args.isEmpty() || it.parameterTypes[0] == boolType)
                    } ?: return@runCatching null
                    val obs = m.invoke(groupService, *args) ?: return@runCatching null
                    rxBlockingFirst(obs, 15L) as? List<*>
                }.getOrNull() ?: continue
                val parsed = parseGroups(list)
                if (parsed.isNotEmpty()) return@runCatching parsed
            }
            emptyList()
        }.onFailure { MotionLog.e("loadMyGroups failed", it) }.getOrDefault(emptyList())
    }

    private fun parseGroups(list: List<*>?): List<SparkTarget> {
        list ?: return emptyList()
        val out = ArrayList<SparkTarget>(list.size)
        for (item in list) {
            if (item == null) continue
            val id = (prop(item, "groupId") as? String)?.trim().orEmpty()
            if (id.isEmpty()) continue
            val name = (prop(item, "groupName") as? String)?.trim().orEmpty().ifEmpty { id }
            out += SparkTarget(id, name)
        }
        return out.distinctBy { it.id }
    }

    private class SendCallback(callbackClass: Class<*>, private val label: String) {
        val state = AtomicInteger(0) // 0 等待 1 成功 -1 失败
        val detail = AtomicReference("")
        private val latch = CountDownLatch(1)

        val proxy: Any = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, args ->
            when (method.name) {
                "b" -> {
                    state.set(1)
                    MotionLog.verbose("send callback success: $label")
                    latch.countDown()
                    null
                }
                "a" -> {
                    state.set(-1)
                    val size = args?.size ?: 0
                    val code = if (size >= 2) args?.get(size - 2)?.toString() ?: "" else ""
                    val msg = if (size >= 1) args?.get(size - 1)?.toString() ?: "" else ""
                    detail.set("code=$code msg=$msg")
                    MotionLog.w("send callback failed: $label code=$code msg=$msg")
                    latch.countDown()
                    null
                }
                "toString" -> "MotionHubSparkCallback"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }

        fun await(timeoutSec: Long): Boolean {
            val finished = runCatching { latch.await(timeoutSec, TimeUnit.SECONDS) }.getOrDefault(false)
            return when {
                state.get() == 1 -> true
                state.get() == -1 -> {
                    MotionLog.w("send failed: $label ${detail.get()}")
                    false
                }
                !finished -> {
                    MotionLog.w("send timeout after ${timeoutSec}s: $label")
                    false
                }
                else -> false
            }
        }
    }

    private fun sendParams(params: Any) {
        if (!HostVersion.isSupported()) throw IllegalStateException("unsupported host version")
        val senderClassName =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "s7k.z" else "g9k.z"
        val sender = loadClass(senderClassName).getDeclaredMethod(
            "b",
            loadClass("com.kwai.feature.api.social.message.send.message.SendMessageParams"),
        ).apply { isAccessible = true }
        sender.invoke(null, params)
    }

    /** 通过快手的全局消息发送框架发送一个表情消息 */
    fun sendEmotionMessage(
        targetType: Int,
        targetId: String,
        emotion: SparkEmotion,
        scene: Int = 0,
        timeoutSec: Long = 10L,
    ): Boolean {
        return runCatching {
            if (!HostVersion.isSupported()) return@runCatching false
            val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
            val kClass = loadClass(if (isLegacy) "sr9.k" else "rs9.k")
            val callbackClass = loadClass(if (isLegacy) "sr9.t" else "rs9.t")
            val label = "emotion target=$targetId type=$targetType emotion=${emotion.packageId}/${emotion.emotionId} interaction=${emotion.interactionType} scene=$scene"
            val cb = SendCallback(callbackClass, label)
            val builder = kClass.getDeclaredMethod(
                "a",
                String::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                callbackClass,
            ).apply { isAccessible = true }
            val params = builder.invoke(
                null,
                "MotionHub_Spark",
                targetType,
                targetId,
                emotion.packageId,
                emotion.emotionId,
                emotion.interactionType,
                scene,
                cb.proxy,
            ) ?: return@runCatching false
            MotionLog.verbose("send submit: $label")
            sendParams(params)
            cb.await(timeoutSec)
        }.onFailure { MotionLog.e("sendEmotionMessage failed", it) }.getOrDefault(false)
    }

    /** 旧版文本续火动作已移除：不再发送文字提示，统一使用快手表情消息。 */
    fun invokeActionUrl(url: String): Boolean {
        val context: Context = HookEnv.topActivity ?: HookEnv.hostApp
        if (!HostVersion.isSupported()) return false
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        var invoked = false
        runCatching {
            val fClass = loadClass(if (isLegacy) "bkd.f" else "rkd.f")
            val request = fClass.getDeclaredMethod("i", Context::class.java, String::class.java)
                .invoke(null, context, url)
            val eClass = loadClass(if (isLegacy) "ujd.e" else "kkd.e")
            val dispatch = eClass.methods.firstOrNull { it.name == "d" && it.parameterCount == 2 }
                ?: return@runCatching
            dispatch.invoke(null, request, null)
            invoked = true
            MotionLog.verbose("invokeActionUrl KRouter: ${url.take(220)}")
        }.onFailure { MotionLog.w("invokeActionUrl KRouter failed: $url -> ${it.message}") }
        if (invoked) return true

        runCatching {
            val schemeService = service(1502330936)
            val wrapperClass: String? = if (isLegacy) "ep9.b" else null
            val methodName = if (isLegacy) "c" else "a"
            if (wrapperClass != null) {
                val wrapper = loadClass(wrapperClass)
                    .getDeclaredConstructor(Context::class.java, String::class.java)
                    .newInstance(context, url)
                val handle = schemeService.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 1 && it.parameterTypes[0].isInstance(wrapper)
                } ?: schemeService.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 1
                }
                if (handle != null) {
                    handle.invoke(schemeService, wrapper)
                    invoked = true
                    MotionLog.verbose("invokeActionUrl messageScheme: ${url.take(220)}")
                }
            } else {
                val handle = schemeService.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 2 &&
                        it.parameterTypes[0] == Context::class.java &&
                        it.parameterTypes[1] == String::class.java
                } ?: schemeService.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 2 &&
                        it.parameterTypes[1] == String::class.java
                }
                if (handle != null) {
                    handle.invoke(schemeService, context, url)
                    invoked = true
                    MotionLog.verbose("invokeActionUrl messageScheme: ${url.take(220)}")
                }
            }
        }.onFailure { MotionLog.e("invokeActionUrl messageScheme failed: $url", it) }
        return invoked
    }

    fun isSparkLit(imprintList: List<*>?): Boolean {
        imprintList ?: return false
        for (item in imprintList) {
            if (item == null) continue
            val type = (prop(item, "imprintType") as? Number)?.toInt() ?: continue
            if (type != 1) continue
            val extra = prop(item, "extraInfo") as? Map<*, *>
            val status = extra?.get("imprintStatus")?.toString()
            if (status == "0") return true
        }
        return false
    }

    private fun service(id: Int): Any {
        if (!HostVersion.isSupported()) throw IllegalStateException("unsupported host version")
        val className =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "vbn.b" else "sdn.b"
        val cls = loadClass(className)
        val method = cls.methods.firstOrNull {
            it.name == "b" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                java.lang.reflect.Modifier.isStatic(it.modifiers)
        } ?: throw IllegalStateException("服务 $id 定位方法不存在")
        return runCatching { method.invoke(null, id) }.getOrNull()
            ?: throw IllegalStateException("服务 $id 不存在")
    }

    private fun unwrapGan(raw: Any?): Any? {
        raw ?: return null
        val wrapperClass =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "gan.d" else "dcn.d"
        if (raw.javaClass.name != wrapperClass) return raw
        return runCatching {
            raw.javaClass.getMethod("a").invoke(raw)
        }.getOrNull() ?: field(raw, "a")
    }

    private fun unwrapResponseData(obj: Any?): Any? {
        obj ?: return null
        if (obj.javaClass.name == "com.yxcorp.gifshow.model.ResponseData") {
            return field(obj, "mData") ?: runCatching { obj.javaClass.getMethod("getData").invoke(obj) }.getOrNull()
        }
        return obj
    }

    private fun rxBlockingFirst(observable: Any, timeoutSec: Long = 20): Any? {
        val observableClass = loadClass("io.reactivex.Observable")
        var target = observable
        runCatching {
            val timeout = observableClass.methods.firstOrNull {
                it.name == "timeout" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Long::class.javaPrimitiveType
            }
            if (timeout != null) {
                timeout.invoke(observable, timeoutSec, TimeUnit.SECONDS)?.let { target = it }
            }
        }
        val blockingFirst = observableClass.getMethod("blockingFirst")
        return blockingFirst.invoke(target)
    }

    private fun toJson(obj: Any?): String? {
        if (obj == null) return null
        return runCatching {
            val gsonClass = loadClass("com.google.gson.Gson")
            val gson = gsonClass.getDeclaredConstructor().newInstance()
            val method = gsonClass.methods.firstOrNull {
                (it.name == "q" || it.name == "toJson") && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Any::class.java && it.returnType == String::class.java
            }
            method?.invoke(gson, obj) as? String
        }.onFailure { MotionLog.w("toJson failed: ${it.message}") }.getOrNull()
    }

    private fun loadClass(name: String): Class<*> = Class.forName(name, false, HookEnv.hostClassLoader)

    private fun field(obj: Any?, name: String): Any? {
        obj ?: return null
        val f = obj.javaClass.allFields().firstOrNull { it.name == name } ?: return null
        f.isAccessible = true
        return runCatching { f.get(obj) }.getOrNull()
    }

    private fun prop(obj: Any?, name: String): Any? {
        obj ?: return null
        field(obj, name)?.let { return it }
        val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
        val m = obj.javaClass.allMethods().firstOrNull {
            it.parameterCount == 0 && (it.name == name || it.name == getter)
        } ?: return null
        m.isAccessible = true
        return runCatching { m.invoke(obj) }.getOrNull()
    }
}

data class SparkTarget(val id: String, val name: String)

data class SparkEmotion(
    val packageId: String,
    val emotionId: String,
    val interactionType: Int,
)

/** 自动续火花的好友/群聊配置，存储在模块加密配置中。 */
object SparkConfig {
    private const val KEY_FRIENDS = "spark_friends_json"
    private const val KEY_GROUPS = "spark_groups_json"
    private const val KEY_FRIEND_EMOTION = "spark_friend_emotion_json"
    private const val KEY_GROUP_EMOTION = "spark_group_emotion_json"
    private const val KEY_TOAST_ENABLED = "spark_toast_enabled"
    private const val KEY_EMOJI_COUNT = "spark_emoji_count"

    fun getFriends(): List<SparkTarget> = parse(Config.getString(KEY_FRIENDS, "[]"))
    fun getGroups(): List<SparkTarget> = parse(Config.getString(KEY_GROUPS, "[]"))

    fun isToastEnabled(): Boolean = runCatching {
        Config.getBoolean(KEY_TOAST_ENABLED, true)
    }.getOrDefault(true)

    fun setToastEnabled(enabled: Boolean) {
        Config.putBoolean(KEY_TOAST_ENABLED, enabled)
        Config.flush()
    }

    fun getEmojiCount(): Int = runCatching {
        Config.getInt(KEY_EMOJI_COUNT, 1)
    }.getOrDefault(1).coerceIn(1, 99)

    fun setEmojiCount(count: Int) {
        Config.putInt(KEY_EMOJI_COUNT, count.coerceIn(1, 99))
        Config.flush()
    }

    fun addFriend(id: String, name: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty() || getFriends().any { it.id == cleanId }) return
        setFriends(getFriends() + SparkTarget(cleanId, name.trim().ifEmpty { cleanId }))
    }

    fun removeFriend(id: String) = setFriends(getFriends().filterNot { it.id == id })

    fun addGroup(id: String, name: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty() || getGroups().any { it.id == cleanId }) return
        setGroups(getGroups() + SparkTarget(cleanId, name.trim().ifEmpty { cleanId }))
    }

    fun removeGroup(id: String) = setGroups(getGroups().filterNot { it.id == id })

    fun setFriends(list: List<SparkTarget>) = Config.putString(KEY_FRIENDS, encode(list))
    fun setGroups(list: List<SparkTarget>) = Config.putString(KEY_GROUPS, encode(list))

    // v2：旧版在部分好友发送失败时也会错误标记“今日已执行”，升级后换 key 避免被旧标记阻塞
    fun lastRunDate(uid: String): String = Config.getString("spark_last_run_v2_$uid", "")
    fun setLastRunDate(uid: String, date: String) = Config.putString("spark_last_run_v2_$uid", date)
    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun getFriendFallbackEmotion(): SparkEmotion? = decodeEmotion(Config.getString(KEY_FRIEND_EMOTION, ""))
    fun setFriendFallbackEmotion(emotion: SparkEmotion?) {
        if (emotion == null || emotion.packageId.isEmpty() || emotion.emotionId.isEmpty()) return
        Config.putString(KEY_FRIEND_EMOTION, encodeEmotion(emotion))
    }

    fun getGroupFallbackEmotion(): SparkEmotion? = decodeEmotion(Config.getString(KEY_GROUP_EMOTION, ""))
    fun setGroupFallbackEmotion(emotion: SparkEmotion?) {
        if (emotion == null || emotion.packageId.isEmpty() || emotion.emotionId.isEmpty()) return
        Config.putString(KEY_GROUP_EMOTION, encodeEmotion(emotion))
    }

    private fun encode(list: List<SparkTarget>): String {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        return arr.toString()
    }

    private fun parse(text: String): List<SparkTarget> = runCatching {
        val arr = JSONArray(text)
        val out = ArrayList<SparkTarget>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            if (id.isEmpty()) continue
            out += SparkTarget(id, obj.optString("name").ifEmpty { id })
        }
        out
    }.getOrDefault(emptyList())

    private fun encodeEmotion(e: SparkEmotion): String =
        JSONObject().put("packageId", e.packageId).put("emotionId", e.emotionId)
            .put("interactionType", e.interactionType).toString()

    private fun decodeEmotion(text: String): SparkEmotion? {
        if (text.isBlank()) return null
        return runCatching {
            val obj = JSONObject(text)
            val pkg = obj.optString("packageId")
            val eid = obj.optString("emotionId")
            if (pkg.isEmpty() || eid.isEmpty()) null
            else SparkEmotion(pkg, eid, obj.optInt("interactionType", 0))
        }.getOrNull()
    }
}
