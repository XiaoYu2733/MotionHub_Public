package com.haifeng.motionhub.core.parser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.haifeng.motionhub.R
import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.hook.annotation.API
import com.haifeng.motionhub.core.hook.base.BaseHookItem
import com.haifeng.motionhub.core.hook.hook
import com.haifeng.motionhub.core.hook.hookAfter
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.util.callMethod
import com.haifeng.motionhub.core.util.findMethodOrNull
import com.haifeng.motionhub.core.util.getFieldValueOrNull
import com.haifeng.motionhub.core.util.toHostClassOrNull
import com.haifeng.motionhub.ui.ImageSaveDialogManager
import com.haifeng.motionhub.ui.ToastManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * 视频解析下载功能：无开关，始终注入到快手分享菜单最下方。
 * 兼容旧版分享面板 PhotoSharePresenter 与 sharelib 新版 SharePanelFragment。
 */
@API("分享菜单媒体下载")
object VideoParserEntry : BaseHookItem() {
    override val loadInSafeMode: Boolean get() = true

    override fun loadHook(classLoader: ClassLoader) {
        if (!HostVersion.isSupported()) {
            HookEnv.log("video parser: unsupported host version")
            return
        }
        installMediaCapture()
        installLegacyShareHook()
        installSharelibHook()
    }

    // ---------------------------------------------------------------- 数据捕获

    private fun installMediaCapture() {
        if (!HostVersion.isSupported()) return
        val qphotoClass = ShareMediaStore.qphotoClass()
        val baseFeedClass = ShareMediaStore.baseFeedClass()

        // 1) 滑播桥接事件：构造函数捕获或路由方法捕获
        val isLegacy = HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705
        val captureClassName = if (isLegacy) "hkh.c" else "hkh.a"
        val captureClass = captureClassName.toHostClassOrNull()
        if (captureClass != null && qphotoClass != null) {
            val captureMethod: String? = if (isLegacy) null else "a"
            val captureParamCount = if (isLegacy) 1 else 2
            if (captureMethod == null) {
                var count = 0
                captureClass.declaredConstructors.forEach { ctor ->
                    if (ctor.parameterCount == captureParamCount &&
                        qphotoClass.isAssignableFrom(ctor.parameterTypes[0])
                    ) {
                        runCatching {
                            ctor.hook(before = { p -> ShareMediaStore.setFromQPhoto(p.args.getOrNull(0)) })
                            count++
                        }.onFailure { MotionLog.w("hook $captureClassName constructor failed: ${it.message}") }
                    }
                }
                HookEnv.log("video parser capture $captureClassName: hooked=$count")
            } else {
                val routeMethod = captureClass.findMethodOrNull {
                    it.declaringClass == captureClass &&
                        it.name == captureMethod &&
                        it.parameterCount == captureParamCount &&
                        qphotoClass.isAssignableFrom(it.parameterTypes[0])
                }
                routeMethod?.hook(before = { p ->
                    ShareMediaStore.setFromQPhoto(p.args.getOrNull(0))
                })
                HookEnv.log("video parser capture $captureClassName.$captureMethod: hooked=${routeMethod != null}")
            }
        } else {
            HookEnv.log(
                "video parser capture $captureClassName missing: " +
                    "cls=${captureClass != null} qphoto=${qphotoClass != null}"
            )
        }

        // 2) OperationModel(BaseFeed ...) 兜底捕获
        val operationModelClass = "com.yxcorp.gifshow.share.OperationModel"
        val operationModel = operationModelClass.toHostClassOrNull()
        if (operationModel != null && baseFeedClass != null) {
            var count = 0
            operationModel.declaredConstructors.forEach { ctor ->
                val index = ctor.parameterTypes.indexOfFirst { it == baseFeedClass }
                if (index >= 0) {
                    runCatching {
                        ctor.hook(before = { p -> ShareMediaStore.setFromFeed(p.args.getOrNull(index)) })
                        count++
                    }.onFailure { MotionLog.w("hook OperationModel constructor failed: ${it.message}") }
                }
            }
            HookEnv.log("video parser capture $operationModelClass: hooked=$count")
        } else {
            HookEnv.log(
                "video parser capture $operationModelClass missing: " +
                    "cls=${operationModel != null} feed=${baseFeedClass != null}"
            )
        }

        // 3) 分享面板控制器构造时，配置对象/监听器里会持有 QPhoto
        val controllerClassName = "com.kwai.sharelib.a"
        val controller = controllerClassName.toHostClassOrNull()
        if (controller != null) {
            var count = 0
            controller.declaredConstructors.forEach { ctor ->
                runCatching {
                    ctor.hook(before = { p ->
                        for (arg in p.args) ShareMediaStore.captureFromObject(arg)
                    })
                    count++
                }.onFailure { MotionLog.w("hook $controllerClassName constructor failed: ${it.message}") }
            }
            HookEnv.log("video parser capture $controllerClassName: hooked=$count")
        } else {
            HookEnv.log("video parser capture $controllerClassName missing")
        }

        // 4) 分享入口方法
        val shareQClass = "com.yxcorp.gifshow.share.q"
        val shareQMethod = if (isLegacy) "zA0" else "kA0"
        val shareQ = shareQClass.toHostClassOrNull()
        val shareGo = shareQ?.findMethodOrNull {
            it.name == shareQMethod && it.parameterCount >= 2
        }
        shareGo?.hook(before = { p ->
            for (arg in p.args) ShareMediaStore.captureFromObject(arg)
        })
        HookEnv.log("video parser capture $shareQClass.$shareQMethod: hooked=${shareGo != null}")
    }

    // ---------------------------------------------------------------- 旧版分享面板

    private fun installLegacyShareHook() {
        val presenterClass = "com.yxcorp.gifshow.homepage.presenter.PhotoSharePresenter"
        val triggerMethod =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "yi" else "Gi"
        val cls = presenterClass.toHostClassOrNull()
        if (cls == null) {
            HookEnv.log("video parser legacy presenter not found")
            return
        }
        // 仅 hook 分享面板展开填充入口（必须无参且返回 void）
        val entry = cls.findMethodOrNull {
            it.declaringClass == cls &&
                it.name == triggerMethod &&
                it.parameterCount == 0 &&
                it.returnType == Void.TYPE
        }
        entry?.hookAfter { p ->
            val presenter = p.thisObject
            if (presenter != null) scheduleLegacyInject(presenter, 0)
        }
        HookEnv.log("video parser legacy hooks: $triggerMethod=${entry != null}")
    }

    private fun scheduleLegacyInject(presenter: Any, attempt: Int) {
        HookEnv.runOnUi {
            val root = runCatching { presenter.getFieldValueOrNull("o") as? View }.getOrNull()
            if (root != null && !root.isAttachedToWindow && attempt > 5) return@runOnUi
            val done = runCatching { tryInjectLegacy(presenter, root) }
                .onFailure { MotionLog.w("inject legacy share panel failed: ${it.message}", it) }
                .getOrDefault(false)
            if (!done && attempt < 20) {
                HookEnv.postDelayed(if (attempt < 5) 60L else 150L) {
                    scheduleLegacyInject(presenter, attempt + 1)
                }
            }
        }
    }

    private fun tryInjectLegacy(presenter: Any, cachedRoot: View?): Boolean {
        val root = cachedRoot ?: presenter.getFieldValueOrNull("o") as? View ?: return false
        if (root.parent == null) return false
        val qphotoGetter =
            if (HostVersion.getVersionCode() == HostVersion.KUAISHOU_14_11_20_51705) "ti" else "Bi"
        val qphoto = presenter.getFieldValueOrNull("e")
            ?: runCatching { presenter.callMethod(qphotoGetter) }.getOrNull()
            ?: return false
        ShareMediaStore.setFromQPhoto(qphoto)
        val info = ShareMediaStore.resolveCurrent() ?: return false
        val rv = presenter.getFieldValueOrNull("q") as? View ?: findRecyclerView(root) ?: return false
        val container = findContainer(rv, root) ?: return false
        val activity = (root.context as? Activity) ?: HookEnv.topActivity
        return ShareDownloadBar.inject(container, rv, info, activity)
    }

    // ---------------------------------------------------------------- 新版 sharelib 分享面板

    private fun installSharelibHook() {
        val panelClass = "com.kwai.sharelib.ui.SharePanelFragment"
        val cls = panelClass.toHostClassOrNull()
        if (cls == null) {
            HookEnv.log("video parser sharelib panel not found")
            return
        }
        val onViewCreated = cls.findMethodOrNull {
            it.name == "onViewCreated" && it.parameterCount == 2 &&
                it.parameterTypes[0] == View::class.java &&
                it.parameterTypes[1] == Bundle::class.java
        }
        onViewCreated?.hookAfter { p ->
            val fragment = p.thisObject ?: return@hookAfter
            val view = p.args.getOrNull(0) as? View
            scheduleSharelibInject(fragment, view, 0)
        }

        val getRecyclerView = cls.findMethodOrNull {
            it.name == "getRecyclerView" && it.parameterCount == 0
        }
        getRecyclerView?.hookAfter { p ->
            val fragment = p.thisObject ?: return@hookAfter
            val rv = p.result as? View ?: return@hookAfter
            val root = runCatching { fragment.callMethod("getView") as? View }.getOrNull() ?: rv.rootView
            HookEnv.runOnUi {
                runCatching { tryInjectSharelib(fragment, root, rv) }
                    .onFailure { MotionLog.w("inject sharelib panel(rv) failed: ${it.message}", it) }
            }
        }
        HookEnv.log("video parser sharelib hooks: onViewCreated=${onViewCreated != null} getRecyclerView=${getRecyclerView != null}")
    }

    private fun scheduleSharelibInject(fragment: Any, rootHint: View?, attempt: Int) {
        HookEnv.runOnUi {
            val root = rootHint
                ?: runCatching { fragment.callMethod("getView") as? View }.getOrNull()
            if (root != null && !root.isAttachedToWindow && attempt > 6) return@runOnUi
            val rv = runCatching { fragment.getFieldValueOrNull("c") as? View }.getOrNull()
                ?: runCatching { fragment.callMethod("getRecyclerView") as? View }.getOrNull()
                ?: root?.let { findRecyclerView(it) }
            val done = if (root != null && rv != null) {
                runCatching { tryInjectSharelib(fragment, root, rv) }
                    .onFailure { MotionLog.w("inject sharelib panel failed: ${it.message}", it) }
                    .getOrDefault(false)
            } else {
                false
            }
            if (!done && attempt < 40) {
                HookEnv.postDelayed(if (attempt < 6) 60L else 150L) {
                    scheduleSharelibInject(fragment, rootHint, attempt + 1)
                }
            } else if (!done) {
                HookEnv.log(
                    "video parser sharelib inject gave up: root=${root != null} " +
                        "rv=${rv?.javaClass?.name} info=${ShareMediaStore.resolveCurrent() != null}"
                )
            }
        }
    }

    private fun tryInjectSharelib(fragment: Any, root: View, rv: View): Boolean {
        val info = ShareMediaStore.resolveCurrent() ?: return false
        val container = findContainer(rv, root) ?: return false
        val activity = (root.context as? Activity)
            ?: runCatching { fragment.callMethod("getActivity") as? Activity }.getOrNull()
            ?: HookEnv.topActivity
        return ShareDownloadBar.inject(container, rv, info, activity)
    }

    // ---------------------------------------------------------------- 视图查找

    private fun findContainer(anchor: View, root: View): ViewGroup? {
        var current: View? = anchor.parent as? View
        while (current != null) {
            if (current is LinearLayout) return current
            if (current === root) break
            current = current.parent as? View
        }
        return root as? LinearLayout
            ?: (root as? ViewGroup)?.let { findFirstLinearLayout(it) }
    }

    private fun findFirstLinearLayout(group: ViewGroup): LinearLayout? {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is LinearLayout) return child
            if (child is ViewGroup) findFirstLinearLayout(child)?.let { return it }
        }
        return null
    }

    private fun findRecyclerView(root: View): View? {
        if (isRecyclerView(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findRecyclerView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun isRecyclerView(view: View): Boolean {
        val name = view.javaClass.name
        return name == "androidx.recyclerview.widget.RecyclerView" ||
            name == "android.support.v7.widget.RecyclerView" ||
            name.endsWith("RecyclerView")
    }
}

enum class DownloadKind {
    VIDEO, COVER, DYNAMIC, AUDIO, IMAGE
}

/** 单张图片下载任务：liveVideoUrls 非空表示实况/动态图，会封装成实况照片保存 */
data class ImageDownloadItem(
    val url: String,
    val index: Int,
    val liveVideoUrls: List<String> = emptyList(),
    val alternateUrls: List<String> = emptyList(),
) {
    val isLivePhoto: Boolean get() = liveVideoUrls.isNotEmpty()
}

/** 统一把解析到的媒体下载到系统 Download 目录。 */
object MediaDownloader {
    private val UA: String
        get() = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36 Kwai/${HookEnv.hostVersionName.ifEmpty { HostVersion.defaultVersionName }}"

    private val executor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "MotionHub-Download").apply { isDaemon = true }
    }

    fun downloadSingleAsync(
        context: Context,
        info: ShareMediaInfo,
        kind: DownloadKind,
        urls: List<String>,
        label: String,
        onMessage: (String) -> Unit,
    ) {
        val candidates = urls.filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) return
        val appContext = context.applicationContext
        executor.execute {
            postUi { onMessage("开始下载$label…") }
            var lastError: Throwable? = null
            for ((index, url) in candidates.withIndex()) {
                try {
                    val fileName = downloadBlocking(appContext, url, info.baseName, kind, 1)
                    postUi { onMessage("$label 已保存到 Download：$fileName") }
                    return@execute
                } catch (t: Throwable) {
                    lastError = t
                    MotionLog.w(
                        "download $label attempt ${index + 1}/${candidates.size} failed: ${t.message}",
                        t,
                    )
                }
            }
            postUi {
                onMessage("下载$label 失败：${lastError?.message ?: "未知错误"}")
            }
        }
    }

    fun downloadImagesAsync(
        context: Context,
        baseName: String,
        items: List<ImageDownloadItem>,
        onMessage: (String) -> Unit,
    ) {
        if (items.isEmpty()) return
        val appContext = context.applicationContext
        executor.execute {
            postUi { onMessage("开始下载 ${items.size} 张图片…") }
            var success = 0
            var failed = 0
            var liveSaved = 0
            var liveFallback = 0
            items.forEach { item ->
                runCatching {
                    if (item.isLivePhoto) {
                        try {
                            val name = saveLivePhotoAsync(appContext, item, baseName)
                            liveSaved++
                            name
                        } catch (t: Throwable) {
                            MotionLog.w(
                                "save live photo #${item.index} failed, fallback static: ${t.message}",
                                t,
                            )
                            liveFallback++
                            downloadImageWithMirrors(appContext, baseName, item)
                        }
                    } else {
                        downloadImageWithMirrors(appContext, baseName, item)
                    }
                }.onSuccess { success++ }.onFailure {
                    failed++
                    MotionLog.w("download image #${item.index} failed: ${it.message}", it)
                }
            }
            postUi {
                onMessage(
                    when {
                        failed == 0 && liveSaved == 0 && liveFallback == 0 ->
                            "图片已保存到 Download：共 $success 张"
                        failed == 0 && liveFallback > 0 ->
                            "图片已保存到 Download：共 $success 张（$liveSaved 张动态图已存为实况照片，$liveFallback 张动态图转换失败已存静态）"
                        failed == 0 ->
                            "图片已保存到 Download：共 $success 张（含 $liveSaved 张动态图已存为实况照片）"
                        success == 0 -> "图片下载失败（$failed 张）"
                        else -> "图片保存完成：成功 $success 张，失败 $failed 张"
                    }
                )
            }
        }
    }

    private fun downloadImageWithMirrors(
        context: Context,
        baseName: String,
        item: ImageDownloadItem,
    ): String {
        val candidates = buildList {
            if (item.url.isNotBlank()) add(item.url)
            item.alternateUrls.forEach { if (it.isNotBlank()) add(it) }
        }.distinct()
        if (candidates.isEmpty()) throw IOException("图片地址为空")
        var lastError: Throwable? = null
        for ((idx, url) in candidates.withIndex()) {
            try {
                return downloadBlocking(context, url, baseName, DownloadKind.IMAGE, item.index)
            } catch (t: Throwable) {
                lastError = t
                MotionLog.w(
                    "download image #${item.index} mirror ${idx + 1}/${candidates.size} failed: ${t.message}",
                    t,
                )
            }
        }
        throw lastError ?: IOException("图片下载失败")
    }

    /**
     * 实况图（Live Photo）：下载静态图和动态视频到缓存，优先调用快手宿主自带的实况图编码器
     * 生成相册可识别的动态照片；宿主编码不可用时回退生成标准 Motion Photo JPEG（jpg 内嵌 MP4）。
     */
    private fun saveLivePhotoAsync(
        context: Context,
        item: ImageDownloadItem,
        baseName: String,
    ): String {
        val videoCandidates = item.liveVideoUrls.filter { it.isNotBlank() }.distinct()
        if (videoCandidates.isEmpty()) throw IOException("没有动态图视频地址")
        val imageCandidates = buildList {
            if (item.url.isNotBlank()) add(item.url)
            item.alternateUrls.forEach { if (it.isNotBlank()) add(it) }
        }.distinct()
        if (imageCandidates.isEmpty()) throw IOException("图片地址为空")
        val tmpDir = File(context.cacheDir, "motionhub_live").apply { if (!exists()) mkdirs() }
        val stamp = System.currentTimeMillis()
        val imageSrc = File(tmpDir, "cover_src_$stamp.img")
        val coverJpeg = File(tmpDir, "cover_$stamp.jpg")
        val videoFile = File(tmpDir, "live_src_$stamp.mp4")
        val encoded = File(tmpDir, "live_encoded_$stamp.jpg")
        val motionPhoto = File(tmpDir, "live_motion_$stamp.jpg")
        try {
            downloadToLocalFile(imageCandidates, imageSrc)
            downloadToLocalFile(videoCandidates, videoFile)
            convertToJpeg(imageSrc, coverJpeg)
            var output: File? = null
            if (tryEncodeHostLivePhoto(encoded, coverJpeg, videoFile)) {
                output = encoded
                MotionLog.verbose("live photo #${item.index} encoded by host live-photo provider")
            } else {
                MotionLog.w("host live-photo encode unavailable for #${item.index}, fallback to Motion Photo JPEG")
                createMotionPhotoJpeg(coverJpeg, videoFile, motionPhoto)
                output = motionPhoto
                MotionLog.verbose("live photo #${item.index} encoded as standard Motion Photo JPEG")
            }
            if (output == null || !output.exists() || output.length() <= 0L) {
                throw IOException("动态照片生成失败")
            }
            val safeBase = baseName.ifBlank { "ks_${System.currentTimeMillis()}" }
            val displayName = "${safeBase}_${item.index}.jpg"
            return saveLocalFileToDownloads(context, output, displayName, "image/jpeg")
        } finally {
            runCatching { imageSrc.delete() }
            runCatching { coverJpeg.delete() }
            runCatching { videoFile.delete() }
            runCatching { encoded.delete() }
            runCatching { motionPhoto.delete() }
        }
    }

    private fun convertToJpeg(sourceFile: File, outFile: File) {
        val bitmap = decodeImageFile(sourceFile) ?: throw IOException("无法解码封面图片")
        try {
            FileOutputStream(outFile).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    throw IOException("封面图转 JPEG 失败")
                }
            }
        } finally {
            runCatching { bitmap.recycle() }
        }
        if (!outFile.exists() || outFile.length() <= 0L) throw IOException("封面图转 JPEG 失败")
    }

    private fun decodeImageFile(file: File): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                val source = android.graphics.ImageDecoder.createSource(file)
                android.graphics.ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
        }
        return null
    }

    /** 调用快手的 myf.f.k(...) -> kd6.e.a.h(...) 使用厂商实况照片编码器 */
    private fun tryEncodeHostLivePhoto(outFile: File, jpegFile: File, videoFile: File): Boolean {
        return runCatching {
            val cls = HookEnv.hostClassLoader.loadClass("myf.f")
            val method = cls.methods.firstOrNull {
                it.name == "k" && it.parameterCount == 3 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == String::class.java &&
                    it.parameterTypes[2] == String::class.java &&
                    it.returnType == File::class.java
            } ?: return@runCatching false
            method.isAccessible = true
            val result = method.invoke(null, outFile.absolutePath, jpegFile.absolutePath, videoFile.absolutePath) as? File
            if (result != null && result.exists() && result.canRead() && result.length() > 0) {
                if (result.absolutePath != outFile.absolutePath) {
                    result.copyTo(outFile, overwrite = true)
                    runCatching { result.delete() }
                }
                true
            } else {
                MotionLog.w("host live-photo encoder returned empty result")
                false
            }
        }.onFailure { MotionLog.w("host live-photo encoder failed: ${it.message}", it) }.getOrDefault(false)
    }

    /** 标准 Motion Photo JPEG：XMP (GCamera + Container Directory) + 原始 JPEG + 末尾追加 MP4 */
    private fun createMotionPhotoJpeg(jpegFile: File, videoFile: File, outFile: File) {
        val jpegBytes = jpegFile.readBytes()
        if (jpegBytes.size < 4 || (jpegBytes[0].toInt() and 0xFF) != 0xFF || (jpegBytes[1].toInt() and 0xFF) != 0xD8) {
            throw IOException("不是有效的 JPEG 封面")
        }
        val mp4Length = videoFile.length()
        if (mp4Length <= 0L) throw IOException("动态视频为空")
        val xmpHeader = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        var primaryLength = jpegBytes.size.toLong()
        var xmpBytes = ByteArray(0)
        var stable = false
        for (i in 0 until 5) {
            val xmpText = buildMotionPhotoXmp(primaryLength, mp4Length)
            val bytes = xmpText.toByteArray(Charsets.UTF_8)
            val segmentLength = 2 + xmpHeader.size + bytes.size
            if (segmentLength > 0xFFFF) throw IOException("XMP 数据过长")
            val prefixLength = 2L + 2L + 2L + xmpHeader.size + bytes.size + (jpegBytes.size - 2L)
            xmpBytes = bytes
            if (prefixLength == primaryLength) {
                stable = true
                break
            }
            primaryLength = prefixLength
        }
        if (!stable) {
            // 再按最终长度生成一次 XMP
            xmpBytes = buildMotionPhotoXmp(primaryLength, mp4Length).toByteArray(Charsets.UTF_8)
        }
        val segmentLength = 2 + xmpHeader.size + xmpBytes.size
        if (segmentLength > 0xFFFF) throw IOException("XMP 数据过长")
        FileOutputStream(outFile).use { out ->
            out.write(0xFF)
            out.write(0xD8)
            out.write(0xFF)
            out.write(0xE1)
            out.write(segmentLength and 0xFF)
            out.write((segmentLength ushr 8) and 0xFF)
            out.write(xmpHeader)
            out.write(xmpBytes)
            out.write(jpegBytes, 2, jpegBytes.size - 2)
            videoFile.inputStream().use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
        }
        if (!outFile.exists() || outFile.length() <= jpegBytes.size) {
            throw IOException("Motion Photo JPEG 生成失败")
        }
    }

    private fun buildMotionPhotoXmp(primaryLength: Long, motionLength: Long): String =
        "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
            " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            "  <rdf:Description rdf:about=\"\"\n" +
            "    xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n" +
            "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n" +
            "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n" +
            "    GCamera:MicroVideo=\"1\"\n" +
            "    GCamera:MicroVideoVersion=\"1\"\n" +
            "    GCamera:MicroVideoOffset=\"$motionLength\"\n" +
            "    GCamera:MicroVideoPresentationTimestampUs=\"0\"\n" +
            "    GCamera:MotionPhoto=\"1\"\n" +
            "    GCamera:MotionPhotoVersion=\"1\"\n" +
            "    GCamera:MotionPhotoPresentationTimestampUs=\"0\">\n" +
            "   <Container:Directory>\n" +
            "    <rdf:Seq>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"$primaryLength\" Item:Padding=\"0\"/>\n" +
            "     </rdf:li>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"Motion\" Item:Length=\"$motionLength\" Item:Padding=\"0\"/>\n" +
            "     </rdf:li>\n" +
            "    </rdf:Seq>\n" +
            "   </Container:Directory>\n" +
            "  </rdf:Description>\n" +
            " </rdf:RDF>\n" +
            "</x:xmpmeta>\n" +
            "<?xpacket end=\"w\"?>"

    /**
     * 视频下载音频：优先从视频文件本身提取音轨（保证和视频内实际声音一致），
     * 提取失败时回退到作品配乐地址；静态图片则直接走配乐下载。
     */
    fun downloadVideoAudioAsync(
        context: Context,
        info: ShareMediaInfo,
        label: String,
        onMessage: (String) -> Unit,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            postUi { onMessage("开始下载$label…") }
            var lastError: Throwable? = null
            if (info.videoUrls.isNotEmpty()) {
                try {
                    val fileName = extractAudioFromVideo(appContext, info.videoUrls, info.baseName)
                    postUi { onMessage("$label 已保存到 Download：$fileName") }
                    return@execute
                } catch (t: Throwable) {
                    lastError = t
                    MotionLog.w("extract video audio failed: ${t.message}", t)
                }
            }
            val audioCandidates = info.audioUrls.filter { it.isNotBlank() }.distinct()
            for ((index, url) in audioCandidates.withIndex()) {
                try {
                    val fileName = downloadBlocking(appContext, url, info.baseName, DownloadKind.AUDIO, 1)
                    postUi { onMessage("$label 已保存到 Download：$fileName") }
                    return@execute
                } catch (t: Throwable) {
                    lastError = t
                    MotionLog.w(
                        "download audio fallback ${index + 1}/${audioCandidates.size} failed: ${t.message}",
                        t,
                    )
                }
            }
            postUi {
                onMessage("下载$label 失败：${lastError?.message ?: "未找到音频"}")
            }
        }
    }

    private fun extractAudioFromVideo(
        context: Context,
        videoUrls: List<String>,
        baseName: String,
    ): String {
        val candidates = videoUrls.filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) throw IOException("没有视频地址")
        val tmpDir = File(context.cacheDir, "motionhub_audio").apply { if (!exists()) mkdirs() }
        val stamp = System.currentTimeMillis()
        val videoFile = File(tmpDir, "video_$stamp.mp4")
        val audioFile = File(tmpDir, "audio_$stamp.m4a")
        try {
            downloadToLocalFile(candidates, videoFile)
            val extractor = MediaExtractor()
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            try {
                extractor.setDataSource(videoFile.absolutePath)
                var audioTrackIndex = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        audioFormat = format
                        break
                    }
                }
                if (audioTrackIndex < 0 || audioFormat == null) {
                    throw IOException("视频没有音频轨道")
                }
                extractor.selectTrack(audioTrackIndex)
                val m = MediaMuxer(audioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = m
                val outTrack = m.addTrack(audioFormat)
                m.start()
                muxerStarted = true
                val maxInputSize = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else {
                    0
                }
                val bufferSize = maxInputSize.coerceAtLeast(256 * 1024)
                val buffer = ByteBuffer.allocate(bufferSize)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    buffer.clear()
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    if (sampleSize < 0) break
                    val sampleTime = extractor.sampleTime
                    if (sampleTime < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = sampleTime
                    info.flags = extractor.sampleFlags
                    m.writeSampleData(outTrack, buffer, info)
                    if (!extractor.advance()) break
                }
                m.stop()
                muxerStarted = false
            } finally {
                runCatching { extractor.release() }
                if (muxer != null) {
                    if (muxerStarted) runCatching { muxer.stop() }
                    runCatching { muxer.release() }
                }
            }
            if (!audioFile.exists() || audioFile.length() <= 0L) {
                throw IOException("未提取到音频数据")
            }
            val displayName = "${baseName.ifBlank { "ks_${System.currentTimeMillis()}" }}_audio.m4a"
            return saveLocalFileToDownloads(context, audioFile, displayName, "audio/mp4")
        } finally {
            runCatching { videoFile.delete() }
            runCatching { audioFile.delete() }
        }
    }

    private fun downloadToLocalFile(urls: List<String>, dest: File) {
        var lastError: Throwable? = null
        for (rawUrl in urls) {
            val connection = try {
                openConnection(rawUrl)
            } catch (t: Throwable) {
                lastError = t
                continue
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                FileOutputStream(dest).use { out ->
                    connection.inputStream.use { input ->
                        input.copyTo(out, DEFAULT_BUFFER_SIZE)
                    }
                }
                if (dest.length() > 0L) return
                throw IOException("下载内容为空")
            } catch (t: Throwable) {
                lastError = t
                runCatching { dest.delete() }
            } finally {
                runCatching { connection.disconnect() }
            }
        }
        throw lastError ?: IOException("视频下载失败")
    }

    private fun saveLocalFileToDownloads(
        context: Context,
        file: File,
        displayName: String,
        mime: String,
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法创建下载文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
                } ?: throw IOException("无法写入下载文件")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            return displayName
        }
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        try {
            if (!dir.exists()) dir.mkdirs()
            var target = File(dir, displayName)
            if (target.exists()) {
                val dot = displayName.lastIndexOf('.')
                val name = if (dot > 0) displayName.substring(0, dot) else displayName
                val ext = if (dot > 0) displayName.substring(dot) else ""
                var seq = 1
                while (target.exists()) {
                    target = File(dir, "${name}_${seq}$ext")
                    seq++
                }
            }
            file.inputStream().use { input ->
                target.outputStream().use { out -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
            }
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
            return target.name
        } catch (t: Throwable) {
            if (t is SecurityException) {
                val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(context.filesDir, "Download")
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
                val fallback = File(fallbackDir, displayName)
                file.inputStream().use { input ->
                    fallback.outputStream().use { out -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
                }
                MediaScannerConnection.scanFile(context, arrayOf(fallback.absolutePath), arrayOf(mime), null)
                MotionLog.w("saved extracted audio to app Download dir: ${fallback.absolutePath}")
                return fallback.name
            }
            throw t
        }
    }

    private fun downloadBlocking(
        context: Context,
        rawUrl: String,
        baseName: String,
        kind: DownloadKind,
        index: Int,
    ): String {
        val connection = openConnection(rawUrl)
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val extension = resolveExtension(rawUrl, contentType, kind)
            val mime = resolveMime(contentType, extension, kind)
            val displayName = buildFileName(baseName, kind, index, extension)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveToMediaStore(context, connection, displayName, mime)
            } else {
                saveToLegacyDownloads(context, connection, displayName, mime)
            }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun openConnection(rawUrl: String): HttpURLConnection {
        var currentUrl = rawUrl.trim()
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as? HttpURLConnection)
                ?: throw IOException("不支持的链接")
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Referer", "https://www.kuaishou.com/")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.connect()
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || redirects >= 5) throw IOException("重定向失败")
                currentUrl = if (location.startsWith("http://") || location.startsWith("https://")) {
                    location
                } else {
                    URIResolver.resolve(currentUrl, location)
                }
                redirects++
                continue
            }
            return conn
        }
    }

    private fun saveToMediaStore(
        context: Context,
        connection: HttpURLConnection,
        displayName: String,
        mime: String,
    ): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建下载文件")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                connection.inputStream.use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("无法写入下载文件")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        return displayName
    }

    private fun saveToLegacyDownloads(
        context: Context,
        connection: HttpURLConnection,
        displayName: String,
        mime: String,
    ): String {
        @Suppress("DEPRECATION")
        var dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        var file = File(dir, displayName)
        if (file.exists()) {
            val dot = displayName.lastIndexOf('.')
            val name = if (dot > 0) displayName.substring(0, dot) else displayName
            val ext = if (dot > 0) displayName.substring(dot) else ""
            var seq = 1
            while (file.exists()) {
                file = File(dir, "${name}_${seq}$ext")
                seq++
            }
        }
        try {
            FileOutputStream(file).use { out ->
                connection.inputStream.use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
            }
        } catch (t: Throwable) {
            runCatching { file.delete() }
            if (t is SecurityException) {
                // 无存储权限时回退到宿主专属下载目录，避免直接失败
                val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(context.filesDir, "Download")
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
                val fallback = File(fallbackDir, file.name)
                FileOutputStream(fallback).use { out ->
                    // 连接输入流可能已部分消费，重新打开一次链接
                    reDownload(connection.url.toString(), out)
                }
                MediaScannerConnection.scanFile(context, arrayOf(fallback.absolutePath), arrayOf(mime), null)
                MotionLog.w("saved to app Download dir due to permission: ${fallback.absolutePath}")
                return fallback.name
            }
            throw t
        }
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
        return file.name
    }

    private fun reDownload(url: String, out: java.io.OutputStream) {
        val conn = openConnection(url)
        try {
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            conn.inputStream.use { it.copyTo(out, DEFAULT_BUFFER_SIZE) }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun buildFileName(baseName: String, kind: DownloadKind, index: Int, extension: String): String {
        val safeBase = baseName.ifBlank { "ks_${System.currentTimeMillis()}" }
        return when (kind) {
            DownloadKind.VIDEO -> "${safeBase}_video.$extension"
            DownloadKind.COVER -> "${safeBase}_cover.$extension"
            DownloadKind.DYNAMIC -> "${safeBase}_dynamic.$extension"
            DownloadKind.AUDIO -> "${safeBase}_audio.$extension"
            DownloadKind.IMAGE -> "${safeBase}_${index}.$extension"
        }
    }

    private fun resolveExtension(url: String, contentType: String, kind: DownloadKind): String {
        val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
        val urlExt = path.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
        val imageContentExt = when (contentType) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic", "image/heif" -> "heic"
            "image/bmp" -> "bmp"
            else -> ""
        }
        when (kind) {
            DownloadKind.COVER, DownloadKind.IMAGE -> {
                // 以服务端实际返回的格式为准，避免把动态 WebP/GIF 存成 .jpg 后显示为静态
                if (imageContentExt.isNotEmpty()) return imageContentExt
                if (urlExt in IMAGE_EXTS) return urlExt
                return "jpg"
            }
            DownloadKind.DYNAMIC -> {
                if (imageContentExt == "gif" || imageContentExt == "webp") return imageContentExt
                if (urlExt in IMAGE_EXTS) return urlExt
                return if (imageContentExt.isNotEmpty()) imageContentExt else "webp"
            }
            else -> Unit
        }
        if (urlExt in KNOWN_EXTENSIONS) {
            if (isCompatible(kind, urlExt)) return urlExt
        }
        when (kind) {
            DownloadKind.VIDEO -> return "mp4"
            DownloadKind.AUDIO -> return when {
                urlExt in AUDIO_EXTS -> urlExt
                contentType == "audio/mpeg" -> "mp3"
                contentType == "audio/mp4" || contentType == "audio/x-m4a" -> "m4a"
                contentType == "audio/aac" -> "aac"
                else -> "mp3"
            }
            else -> return "jpg"
        }
    }

    private fun isCompatible(kind: DownloadKind, ext: String): Boolean = when (kind) {
        DownloadKind.VIDEO -> ext in VIDEO_EXTS
        DownloadKind.COVER, DownloadKind.IMAGE -> ext in IMAGE_EXTS
        DownloadKind.DYNAMIC -> ext in IMAGE_EXTS || ext in setOf("webp", "gif")
        DownloadKind.AUDIO -> ext in AUDIO_EXTS || ext == "m4a" || ext == "aac" || ext == "ogg"
    }

    private fun resolveMime(contentType: String, extension: String, kind: DownloadKind): String {
        if (contentType.startsWith("video/") || contentType.startsWith("audio/") || contentType.startsWith("image/")) {
            return contentType
        }
        val fromMap = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        if (!fromMap.isNullOrBlank()) return fromMap
        return when (kind) {
            DownloadKind.VIDEO -> "video/mp4"
            DownloadKind.COVER, DownloadKind.IMAGE -> "image/jpeg"
            DownloadKind.DYNAMIC -> "image/webp"
            DownloadKind.AUDIO -> "audio/mpeg"
        }
    }

    private fun postUi(block: () -> Unit) = HookEnv.runOnUi(block)

    private val VIDEO_EXTS = setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv", "flv")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac", "opus")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")
    private val KNOWN_EXTENSIONS = VIDEO_EXTS + AUDIO_EXTS + IMAGE_EXTS

    private object URIResolver {
        fun resolve(base: String, relative: String): String {
            return runCatching { java.net.URI(base).resolve(relative).toString() }.getOrDefault(relative)
        }
    }
}

/** 注入到快手分享菜单最下方的下载按钮栏（无开关，始终生效）。 */
object ShareDownloadBar {
    private const val COLOR_TEXT = 0xFF1A1A1A.toInt()
    private const val COLOR_SUB = 0xFF8A8A8E.toInt()
    private const val COLOR_BUTTON_BG = 0xFFF1F2F4.toInt()
    private const val COLOR_ACCENT = 0xFFFF4C38.toInt()

    fun inject(parent: ViewGroup, anchor: View?, info: ShareMediaInfo, activity: Activity?): Boolean {
        val tagKey = R.id.motionhub_share_parser_tag
        val existing = parent.getTag(tagKey) as? View
        if (existing != null) {
            val existingInfo = existing.getTag(tagKey)
            if (existing.parent === parent && (existingInfo === info || existingInfo == info)) return true
            if (existing.parent === parent) runCatching { parent.removeView(existing) }
            parent.setTag(tagKey, null)
        }
        val bar = build(parent.context, info, activity) ?: return false
        return runCatching {
            val index = parent.childCount
            val params: ViewGroup.LayoutParams = when (parent) {
                is LinearLayout -> LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(parent.context, 4f)
                    bottomMargin = dp(parent.context, 8f)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                else -> ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            bar.setTag(tagKey, info)
            parent.addView(bar, index.coerceIn(0, parent.childCount), params)
            parent.setTag(tagKey, bar)
            MotionLog.i("share download bar injected into ${parent.javaClass.name}")
            true
        }.onFailure {
            MotionLog.w("inject share download bar failed: ${it.message}", it)
        }.getOrDefault(false)
    }

    private fun build(context: Context, info: ShareMediaInfo, activity: Activity?): View? {
        data class Action(val label: String, val onClick: () -> Unit)

        val actions = ArrayList<Action>()
        if (info.dynamicCoverUrls.isNotEmpty()) {
            actions += Action("下载动图") {
                MediaDownloader.downloadSingleAsync(
                    context = context,
                    info = info,
                    kind = DownloadKind.DYNAMIC,
                    urls = info.dynamicCoverUrls,
                    label = "动图",
                ) { msg -> showToast(msg, activity) }
            }
        }
        if (info.videoUrls.isNotEmpty()) {
            actions += Action("下载视频") {
                MediaDownloader.downloadSingleAsync(
                    context = context,
                    info = info,
                    kind = DownloadKind.VIDEO,
                    urls = info.videoUrls,
                    label = "视频",
                ) { msg -> showToast(msg, activity) }
            }
        }
        if (info.coverUrls.isNotEmpty()) {
            actions += Action("下载封面") {
                MediaDownloader.downloadSingleAsync(
                    context = context,
                    info = info,
                    kind = DownloadKind.COVER,
                    urls = info.coverUrls,
                    label = "封面",
                ) { msg -> showToast(msg, activity) }
            }
        }
        if (info.audioUrls.isNotEmpty() || info.videoUrls.isNotEmpty()) {
            actions += Action("下载音频") {
                if (info.videoUrls.isNotEmpty()) {
                    MediaDownloader.downloadVideoAudioAsync(
                        context = context,
                        info = info,
                        label = "音频",
                    ) { msg -> showToast(msg, activity) }
                } else {
                    MediaDownloader.downloadSingleAsync(
                        context = context,
                        info = info,
                        kind = DownloadKind.AUDIO,
                        urls = info.audioUrls,
                        label = "音频",
                    ) { msg -> showToast(msg, activity) }
                }
            }
        }
        if (info.imageUrls.isNotEmpty()) {
            actions += Action("下载图片") {
                val target = activity ?: com.haifeng.motionhub.core.HookEnv.topActivity
                if (target == null || target.isFinishing || target.isDestroyed) {
                    showToast("当前页面不可用，无法打开图片选择窗口", activity)
                } else {
                    ImageSaveDialogManager.show(target, info)
                }
            }
        }
        if (info.caption.isNotBlank()) {
            actions += Action("复制文案") {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (clipboard == null) {
                    showToast("复制失败：剪贴板不可用", activity)
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("快手文案", info.caption))
                    showToast("文案已复制", activity)
                }
            }
        }
        if (actions.isEmpty()) return null

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 10f), dp(context, 8f), dp(context, 10f), dp(context, 8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 14f).toFloat()
                setColor(0xFFFAFAFA.toInt())
                setStroke(dp(context, 0.5f), 0xFFE3E4E8.toInt())
            }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 2f), 0, dp(context, 2f), dp(context, 6f))
        }
        val title = TextView(context).apply {
            text = "MotionHub 下载"
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        header.addView(title)
        val hint = TextView(context).apply {
            text = "  保存到 Download 目录"
            setTextColor(COLOR_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            includeFontPadding = false
        }
        header.addView(hint)
        container.addView(header)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.forEach { action ->
            val button = TextView(context).apply {
                text = action.label
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = true
                setPadding(dp(context, 13f), dp(context, 8f), dp(context, 13f), dp(context, 8f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 10f).toFloat()
                    setColor(COLOR_BUTTON_BG)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    runCatching { action.onClick() }.onFailure {
                        MotionLog.w("share download button failed: ${it.message}", it)
                        showToast("操作失败：${it.message ?: "未知错误"}", activity)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (row.childCount > 0) marginStart = dp(context, 8f)
            }
            row.addView(button, lp)
        }

        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        container.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return container
    }

    private fun showToast(message: String, activity: Activity?) {
        ToastManager.show(message, anchor = activity)
    }

    private fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        ).toInt()
}

/** 从当前分享的作品模型中解析出的可下载媒体信息。 */
data class ShareMediaInfo(
    val photoId: String,
    val baseName: String,
    val caption: String,
    val isVideo: Boolean,
    val videoUrls: List<String>,
    val coverUrls: List<String>,
    /** 动图/动态封面（webp/gif） */
    val dynamicCoverUrls: List<String>,
    val audioUrls: List<String>,
    val imageUrls: List<String>,
    /** 与 imageUrls 下标对应的实况/动态图视频地址（空字符串表示静态图） */
    val imageLiveVideoUrls: List<String> = emptyList(),
    /** 与 imageUrls 下标对应的所有可用图片 CDN 地址（含主地址与备用镜像） */
    val imageMirrorUrls: List<List<String>> = emptyList(),
    /** 与 imageUrls 下标对应的实况/动态图视频候选地址（主地址在前） */
    val imageLiveVideoCandidates: List<List<String>> = emptyList(),
) {
    val hasAny: Boolean
        get() = videoUrls.isNotEmpty() || coverUrls.isNotEmpty() ||
            dynamicCoverUrls.isNotEmpty() || audioUrls.isNotEmpty() || imageUrls.isNotEmpty() ||
            caption.isNotBlank()
}

/** 通过反射解析宿主 QPhoto/BaseFeed 中的视频、封面、动图、音频与图片地址。 */
object ShareMediaResolver {
    fun resolve(qphoto: Any?): ShareMediaInfo? {
        if (qphoto == null) return null
        return runCatching {
            val photoId = (call(qphoto, "getPhotoId") as? String)?.trim().orEmpty()
            val imageGroups = extractImageUrlGroups(qphoto)
            val imageUrls = imageGroups.map { it.first() }
            val liveCandidates = extractImageLiveVideoCandidates(qphoto, imageUrls.size)
            val imageLiveVideoUrls = liveCandidates.map { it.firstOrNull().orEmpty() }
            val media = ShareMediaInfo(
                photoId = photoId,
                baseName = safeBaseName(photoId),
                caption = extractCaption(qphoto),
                isVideo = call(qphoto, "isVideoType") as? Boolean
                    ?: ((call(qphoto, "getVideoUrls") != null) || !((call(qphoto, "getVideoUrl") as? String).isNullOrBlank())),
                videoUrls = extractVideoUrls(qphoto),
                coverUrls = extractCoverUrls(qphoto),
                dynamicCoverUrls = extractDynamicCoverUrls(qphoto),
                audioUrls = extractAudioUrls(qphoto),
                imageUrls = imageUrls,
                imageLiveVideoUrls = imageLiveVideoUrls,
                imageMirrorUrls = imageGroups,
                imageLiveVideoCandidates = liveCandidates,
            )
            MotionLog.verbose(
                "parser media: photo=$photoId video=${media.videoUrls.size} cover=${media.coverUrls.size} " +
                    "gif=${media.dynamicCoverUrls.size} audio=${media.audioUrls.size} images=${media.imageUrls.size} " +
                    "liveImages=${media.imageLiveVideoUrls.count { it.isNotBlank() }} caption=${media.caption.length}"
            )
            if (media.hasAny) media else null
        }.onFailure { MotionLog.w("resolve share media failed: ${it.message}") }.getOrNull()
    }

    private fun extractVideoUrls(q: Any): List<String> {
        val out = ArrayList<String>()
        out += urlList(call(q, "getVideoUrls"))
        urlOf(call(q, "getVideoUrl"))?.let { out += it }
        return out.filter { isHttpUrl(it) }.distinct()
    }

    private fun extractCaption(q: Any): String {
        val caption = (call(q, "getCaption") as? String)?.trim().orEmpty()
        if (caption.isNotEmpty()) return caption
        return (call(q, "getCaptionTitle") as? String)?.trim().orEmpty()
    }

    private fun extractCoverUrls(q: Any): List<String> {
        val out = ArrayList<String>()
        out += urlList(call(q, "getCoverUrls"))
        urlOf(call(q, "getCoverUrl"))?.let { out += it }
        out += urlList(call(q, "getCoverThumbnailUrls"))
        urlOf(call(q, "getCoverThumbnailUrl"))?.let { out += it }
        return out.filter { isHttpUrl(it) }.distinct()
    }

    private fun extractDynamicCoverUrls(q: Any): List<String> {
        val coverMeta = call(q, "getCoverMeta") ?: return emptyList()
        val out = ArrayList<String>()
        out += urlList(getField(coverMeta, "mWebpGifUrls"))
        return out.filter { isHttpUrl(it) }.distinct()
    }

    private fun extractAudioUrls(q: Any): List<String> {
        val out = ArrayList<String>()
        val music = call(q, "getMusic")
        if (music != null) {
            out += urlList(getField(music, "mUrls"))
            urlOf(call(music, "getUrl"))?.let { out += it }
            urlOf(getField(music, "mUrl"))?.let { out += it }
            urlOf(getField(music, "mPath"))?.let { out += it }
            if (out.isEmpty()) {
                out += urlList(getField(music, "mAccompanimentUrls"))
                out += urlList(getField(music, "mAuditionUrls"))
            }
        }
        urlOf(call(q, "getMusicUrl"))?.let { out += it }

        // 图集/单图的配乐
        val imageMeta = call(q, "getImageMeta")
        if (imageMeta != null) {
            val atlas = getField(imageMeta, "mAtlas") ?: call(imageMeta, "getAtlasInfo")
            if (atlas != null) {
                val path = getField(atlas, "mMusic") as? String
                val prefixes = cdnPrefixes(getField(atlas, "mMusicCdnList"), getField(atlas, "mCdnList"), getField(atlas, "mCdn"))
                buildUrl(prefixes, path)?.let { out += it }
            }
            val single = getField(imageMeta, "mSinglePicture")
            if (single != null) {
                val path = getField(single, "mMusic") as? String
                val prefixes = cdnPrefixes(getField(single, "mMusicCdnList"), getField(single, "mCdnList"), getField(single, "mCdn"))
                buildUrl(prefixes, path)?.let { out += it }
            }
        }
        return out.filter { isHttpUrl(it) }.distinct()
    }

    /**
     * 图集/单图中的实况（Live Photo）动态图：从 QPhoto.getAtlasLivePhotoInfos() 的
     * streamManifest 中解析动态视频地址（含 CDN 备用地址），与 imageUrls 下标一一对应。
     */
    private fun extractImageLiveVideoCandidates(q: Any, imageCount: Int): List<List<String>> {
        if (imageCount <= 0) return emptyList()
        val infos = runCatching { call(q, "getAtlasLivePhotoInfos") }.getOrNull() as? Array<*>
        if (infos == null || infos.isEmpty()) return List(imageCount) { emptyList() }
        val out = ArrayList<List<String>>(imageCount)
        for (index in 0 until imageCount) {
            val info = infos.getOrNull(index)
            var candidates: List<String> = emptyList()
            if (info != null) {
                val isLive = getField(info, "mIsLivePhoto") as? Boolean ?: false
                if (isLive) {
                    candidates = extractLivePhotoVideoCandidates(info)
                    if (candidates.isEmpty()) {
                        MotionLog.w("live photo #$index video url not found (manifest=${getField(info, "mMediaManifest")?.javaClass?.name})")
                    }
                }
            }
            out += candidates
        }
        return out
    }

    private fun extractLivePhotoVideoCandidates(info: Any): List<String> {
        val urls = ArrayList<String>()
        val manifest = getField(info, "mMediaManifest")
        if (manifest != null) {
            val reps = runCatching { call(manifest, "getRepList") }.getOrNull() as? List<*>
            reps?.forEach { rep ->
                urlOf(rep)?.takeIf { isHttpUrl(it) }?.let { urls += it }
            }
            if (urls.isEmpty()) {
                urlOf(runCatching { call(manifest, "getHighestResolutionRep") }.getOrNull())
                    ?.takeIf { isHttpUrl(it) }
                    ?.let { urls += it }
            }
            if (urls.isEmpty()) {
                val raw = (runCatching { call(manifest, "getManifestString") }.getOrNull() as? String)
                    ?: (runCatching { call(manifest, "toJsonString") }.getOrNull() as? String)
                    ?: (getField(manifest, "mManifestString") as? String)
                if (!raw.isNullOrBlank()) {
                    val decoded = runCatching { Uri.decode(raw) }.getOrDefault(raw).replace("\\/", "/")
                    Regex("https?://[^\"'\\\\\\s<>]+").findAll(decoded).forEach { match ->
                        val url = match.value.trim().removeSuffix("\"}").removeSuffix("\\")
                        if (isHttpUrl(url)) urls += url
                    }
                }
            }
        }
        if (urls.isEmpty()) {
            val hasMock = getField(info, "mHasMockFeedLocalVideoUrl") as? Boolean ?: false
            val mock = getField(info, "mMockFeedLocalVideoUrl") as? String
            if (!mock.isNullOrBlank()) {
                normalizeUrl(mock)?.let { urls += it } ?: run {
                    if (hasMock && mock.startsWith("file://")) urls += mock
                }
            }
        }
        if (urls.isEmpty()) return emptyList()
        // 宿主 LivePhotoPlayUrlInfo 使用 repList 末尾项作为动态视频地址，同时保留其他候选做备用
        val unique = urls.distinct()
        val hostOrdered = unique.lastOrNull()?.let { listOf(it) + unique.dropLast(1) } ?: unique
        return withHttpsVariants(hostOrdered).ifEmpty { hostOrdered }
    }

    private fun extractImageUrlGroups(q: Any): List<List<String>> {
        val imageMeta = call(q, "getImageMeta") ?: return emptyList()
        val groups = ArrayList<List<String>>()

        val atlas = getField(imageMeta, "mAtlas") ?: call(imageMeta, "getAtlasInfo")
        if (atlas != null) {
            val list = getField(atlas, "mList") as? Array<*>
            val prefixes = cdnPrefixes(getField(atlas, "mCdnList"), null, getField(atlas, "mCdn"))
            list?.forEach { path ->
                val urls = buildUrls(prefixes, path as? String)
                if (urls.isNotEmpty()) groups += urls
            }
            if (groups.isEmpty()) {
                // 兜底走宿主 getAtlasPhotosCdn(index)，每个下标可能返回多个 CDN 地址
                val size = (list?.size ?: 0).let { if (it > 0) it else intCall(q, "getAtlasListSize") }
                for (i in 0 until size) {
                    val cdnList = call(q, "getAtlasPhotosCdn", i)
                    val urls = withHttpsVariants(urlList(cdnList))
                    if (urls.isNotEmpty()) groups += urls
                }
            }
        }

        if (groups.isEmpty()) {
            val single = getField(imageMeta, "mSinglePicture")
                ?: call(q, "getPureSinglePicture")
                ?: call(q, "getSinglePicture")
            if (single != null) {
                val list = getField(single, "mList") as? Array<*>
                val prefixes = cdnPrefixes(getField(single, "mCdnList"), null, getField(single, "mCdn"))
                list?.forEach { path ->
                    val urls = buildUrls(prefixes, path as? String)
                    if (urls.isNotEmpty()) groups += urls
                }
            }
        }

        // 最后的兜底：直接取 QPhoto.getAtlasList() 中可能带的 URL
        if (groups.isEmpty()) {
            for (url in urlList(call(q, "getAtlasList"))) {
                val urls = withHttpsVariants(listOf(url))
                if (urls.isNotEmpty()) groups += urls
            }
        }

        if (groups.isEmpty()) {
            // 单图作品兜底使用封面
            for (url in extractCoverUrls(q).take(1)) {
                val urls = withHttpsVariants(listOf(url))
                if (urls.isNotEmpty()) groups += urls
            }
        }
        return groups
    }

    private fun buildUrls(prefixes: List<String>, raw: String?): List<String> {
        val path = raw?.trim().orEmpty()
        if (path.isEmpty()) return emptyList()
        normalizeUrl(path)?.let { return withHttpsVariants(listOf(it)) }
        if (path.startsWith("//")) return withHttpsVariants(listOf("https:$path"))
        if (prefixes.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        for (prefix in prefixes) {
            val url = prefix + path
            if (isHttpUrl(url)) out += url
        }
        return withHttpsVariants(out)
    }

    private fun withHttpsVariants(urls: List<String>): List<String> {
        val out = ArrayList<String>(urls.size * 2)
        for (url in urls) {
            if (isHttpUrl(url) && url !in out) out += url
        }
        for (url in out.toList()) {
            if (url.startsWith("http://")) {
                val https = "https://" + url.substring("http://".length)
                if (https !in out) out += https
            }
        }
        return out
    }

    private fun cdnPrefixes(cdnInfoList: Any?, fallbackInfoList: Any?, cdnStringArray: Any?): List<String> {
        val out = ArrayList<String>()
        fun collect(list: Any?) {
            val arr = list as? Array<*> ?: return
            for (item in arr) {
                if (item == null) continue
                val cdn = (getField(item, "mCdn") as? String)?.trim().orEmpty()
                if (cdn.isEmpty()) continue
                if (cdn.startsWith("http://") || cdn.startsWith("https://")) {
                    out += cdn
                } else {
                    val https = getField(item, "mUseHttps") as? Boolean ?: false
                    out += (if (https) "https://" else "http://") + cdn
                }
            }
        }
        collect(cdnInfoList)
        if (out.isEmpty()) collect(fallbackInfoList)
        if (out.isEmpty()) {
            val arr = cdnStringArray as? Array<*>
            arr?.forEach { item ->
                val cdn = (item as? String)?.trim().orEmpty()
                if (cdn.isNotEmpty()) {
                    out += if (cdn.startsWith("http")) cdn else "http://$cdn"
                }
            }
        }
        return out
    }

    private fun buildUrl(prefixes: List<String>, raw: String?): String? {
        val path = raw?.trim().orEmpty()
        if (path.isEmpty()) return null
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        if (path.startsWith("//")) return "https:$path"
        if (prefixes.isEmpty()) return null
        return prefixes.first() + path
    }

    private fun urlList(container: Any?): List<String> {
        if (container == null) return emptyList()
        val out = ArrayList<String>()
        when (container) {
            is String -> urlOf(container)?.let { out += it }
            is Array<*> -> container.forEach { item -> urlOf(item)?.let { out += it } }
            is Iterable<*> -> container.forEach { item -> urlOf(item)?.let { out += it } }
            else -> urlOf(container)?.let { out += it }
        }
        return out
    }

    private fun urlOf(obj: Any?): String? {
        if (obj == null) return null
        if (obj is String) return normalizeUrl(obj)
        val candidates = listOf("getUrl", "getKUrl", "getUrlPattern", "getPath", "getOriginUrl")
        for (name in candidates) {
            val value = call(obj, name) as? String
            normalizeUrl(value)?.let { return it }
        }
        val fieldUrl = getField(obj, "url") as? String
        return normalizeUrl(fieldUrl)
    }

    private fun normalizeUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.startsWith("http://") || text.startsWith("https://")) return text
        if (text.startsWith("//")) return "https:$text"
        return null
    }

    private fun isHttpUrl(url: String): Boolean = url.startsWith("http://") || url.startsWith("https://")

    private fun safeBaseName(photoId: String): String {
        val cleaned = photoId.replace(Regex("[^0-9A-Za-z_\\-]"), "").take(48)
        return if (cleaned.isEmpty() || cleaned == "0") "ks_${System.currentTimeMillis()}" else "ks_$cleaned"
    }

    private fun intCall(obj: Any, name: String, vararg args: Any?): Int =
        (call(obj, name, *args) as? Number)?.toInt() ?: 0

    private fun call(obj: Any?, name: String, vararg args: Any?): Any? {
        obj ?: return null
        return runCatching {
            val method = obj.javaClass.methods.firstOrNull {
                it.name == name && it.parameterCount == args.size
            } ?: return@runCatching null
            method.isAccessible = true
            method.invoke(obj, *args)
        }.getOrNull()
    }

    private fun getField(obj: Any?, name: String): Any? {
        obj ?: return null
        return runCatching {
            var cls: Class<*>? = obj.javaClass
            while (cls != null) {
                val field = cls.declaredFields.firstOrNull { it.name == name }
                if (field != null) {
                    field.isAccessible = true
                    return@runCatching field.get(obj)
                }
                cls = cls.superclass
            }
            null
        }.getOrNull()
    }
}

/**
 * 保存最近一次打开分享面板时对应的作品模型（QPhoto 或 BaseFeed）。
 *
 * 只接受真正的 QPhoto / BaseFeed 对象，避免被其他同形参方法覆盖；
 * 解析结果按捕获序号缓存，重试注入期间不会重复解析。
 */
object ShareMediaStore {
    private val lock = Any()

    @Volatile
    private var classesResolved = false

    @Volatile
    private var qphotoClass: Class<*>? = null

    @Volatile
    private var baseFeedClass: Class<*>? = null

    private var captureSeq = 0L
    private var qphotoSeq = 0L
    private var feedSeq = 0L
    private var qphotoRef: WeakReference<Any>? = null
    private var feedRef: WeakReference<Any>? = null

    private var lastResolvedSeq = -1L
    private var cachedInfo: ShareMediaInfo? = null

    private fun ensureClasses() {
        if (classesResolved) return
        synchronized(lock) {
            if (classesResolved) return
            qphotoClass = runCatching {
                HookEnv.hostClassLoader.loadClass("com.yxcorp.gifshow.entity.QPhoto")
            }.getOrNull()
            baseFeedClass = runCatching {
                HookEnv.hostClassLoader.loadClass("com.kwai.framework.model.feed.BaseFeed")
            }.getOrNull()
            classesResolved = true
        }
    }

    fun qphotoClass(): Class<*>? {
        ensureClasses()
        return qphotoClass
    }

    fun baseFeedClass(): Class<*>? {
        ensureClasses()
        return baseFeedClass
    }

    fun setFromQPhoto(qphoto: Any?) {
        if (qphoto == null) return
        ensureClasses()
        val cls = qphotoClass ?: return
        if (!cls.isInstance(qphoto)) return
        synchronized(lock) {
            if (qphotoRef?.get() === qphoto) return
            captureSeq++
            qphotoSeq = captureSeq
            qphotoRef = WeakReference(qphoto)
        }
    }

    fun setFromFeed(feed: Any?) {
        if (feed == null) return
        ensureClasses()
        val cls = baseFeedClass ?: return
        if (!cls.isInstance(feed)) return
        synchronized(lock) {
            if (feedRef?.get() === feed) return
            captureSeq++
            feedSeq = captureSeq
            feedRef = WeakReference(feed)
        }
    }

    /** 从分享控制器/配置对象中浅层扫描 QPhoto 或 BaseFeed 字段。 */
    fun captureFromObject(obj: Any?) {
        if (obj == null) return
        ensureClasses()
        val qCls = qphotoClass
        val bCls = baseFeedClass
        if (qCls != null && qCls.isInstance(obj)) {
            setFromQPhoto(obj)
            return
        }
        if (bCls != null && bCls.isInstance(obj)) {
            setFromFeed(obj)
            return
        }
        if (obj is String || obj is Number || obj is Boolean || obj is Char || obj.javaClass.isPrimitive) return
        var cls: Class<*>? = obj.javaClass
        var levels = 0
        while (cls != null && cls != Any::class.java && levels < 5) {
            for (field in cls.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val type = field.type
                if (type.isPrimitive) continue
                val isQ = qCls != null && (type == qCls || qCls.isAssignableFrom(type))
                val isB = bCls != null && (type == bCls || bCls.isAssignableFrom(type))
                if (!isQ && !isB) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                if (qCls != null && qCls.isInstance(value)) {
                    setFromQPhoto(value)
                    return
                }
                if (bCls != null && bCls.isInstance(value)) {
                    setFromFeed(value)
                    return
                }
            }
            cls = cls.superclass
            levels++
        }
    }

    fun resolveCurrent(): ShareMediaInfo? {
        synchronized(lock) {
            val seq = captureSeq
            if (lastResolvedSeq == seq) return cachedInfo
            val qphoto = currentQPhotoLocked()
            val info = if (qphoto != null) ShareMediaResolver.resolve(qphoto) else null
            lastResolvedSeq = seq
            cachedInfo = info
            return info
        }
    }

    private fun currentQPhotoLocked(): Any? {
        val qphoto = qphotoRef?.get()
        val feed = feedRef?.get()
        return when {
            qphoto != null && qphotoSeq >= feedSeq -> qphoto
            feed != null -> wrapFeed(feed) ?: qphoto
            else -> qphoto
        }
    }

    private fun wrapFeed(feed: Any): Any? {
        val baseCls = baseFeedClass ?: return null
        val qCls = qphotoClass ?: return null
        if (!baseCls.isInstance(feed)) return null
        return runCatching {
            val ctor = qCls.constructors.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == baseCls
            } ?: qCls.constructors.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0].isAssignableFrom(baseCls) &&
                    it.parameterTypes[0] != Any::class.java
            }
            ctor?.apply { isAccessible = true }?.newInstance(feed)
        }.onFailure { HookEnv.log("wrap BaseFeed to QPhoto failed: ${it.message}") }.getOrNull()
    }
}
