package com.haifeng.motionhub.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haifeng.motionhub.R
import com.haifeng.motionhub.core.HookEnv
import com.haifeng.motionhub.core.util.HostVersion
import com.haifeng.motionhub.core.log.MotionLog
import com.haifeng.motionhub.core.parser.ImageDownloadItem
import com.haifeng.motionhub.core.parser.MediaDownloader
import com.haifeng.motionhub.core.parser.ShareMediaInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

/** 图片批量保存弹窗：始终展示可滑动网格，支持逐张勾选/全选后批量保存到 Download。 */
object ImageSaveDialogManager {
    fun show(activity: Activity, info: ShareMediaInfo) {
        val urls = info.imageUrls
        if (urls.isEmpty()) return
        val liveVideoUrls = info.imageLiveVideoUrls
        val mirrorUrls = info.imageMirrorUrls
        val liveCandidates = info.imageLiveVideoCandidates
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity, R.style.Theme_MotionHub_FullScreenDialog)
        val host = DialogComposeHost(dialog.context)
        host.setContent {
            MiuixTheme(colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                ImageSaveDialogContent(
                    urls = urls,
                    liveVideoUrls = liveVideoUrls,
                    mirrorUrls = mirrorUrls,
                    onDismiss = { runCatching { dialog.dismiss() } },
                    onSave = { selectedIndices ->
                        runCatching { dialog.dismiss() }
                        val items = selectedIndices.map { idx ->
                            val primary = urls[idx]
                            val mirrors = mirrorUrls.getOrNull(idx).orEmpty()
                            val liveList = liveCandidates.getOrNull(idx).orEmpty().ifEmpty {
                                listOfNotNull(liveVideoUrls.getOrNull(idx)?.takeIf { it.isNotBlank() })
                            }
                            ImageDownloadItem(
                                url = primary,
                                index = idx + 1,
                                liveVideoUrls = liveList,
                                alternateUrls = mirrors.filter { it != primary },
                            )
                        }
                        MediaDownloader.downloadImagesAsync(
                            context = activity,
                            baseName = info.baseName,
                            items = items,
                        ) { message ->
                            ToastManager.show(message, anchor = activity)
                        }
                    },
                )
            }
        }
        dialog.setContentView(host)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            val window = dialog.window ?: return@setOnShowListener
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        runCatching { dialog.show() }.onFailure {
            MotionLog.w("show image dialog failed: ${it.message}", it)
        }
    }
}

@Composable
private fun ImageSaveDialogContent(
    urls: List<String>,
    liveVideoUrls: List<String>,
    mirrorUrls: List<List<String>>,
    onDismiss: () -> Unit,
    onSave: (List<Int>) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    var selected by remember(urls) { mutableStateOf(urls.indices.toSet()) }
    val liveCount = urls.indices.count { liveVideoUrls.getOrNull(it).orEmpty().isNotBlank() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val height = minOf(screenHeight * 0.84f, screenHeight - 72.dp).coerceAtLeast(300.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.36f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .padding(horizontal = 14.dp, vertical = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = colors.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(height)
                        .padding(horizontal = 14.dp, vertical = 14.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "下载图片",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = if (liveCount > 0) {
                                    "共 ${urls.size} 张（含 $liveCount 张动态图，保存为动态照片）"
                                } else {
                                    "共 ${urls.size} 张，滑动选择需要保存的图片"
                                },
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                        Text(
                            text = "已选 ${selected.size}/${urls.size}",
                            fontSize = 13.sp,
                            color = colors.primary,
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(urls) { index, url ->
                            val checked = index in selected
                            val candidates = mirrorUrls.getOrNull(index).orEmpty().let {
                                if (it.isEmpty()) listOf(url) else it
                            }
                            ImageGridCell(
                                urls = candidates,
                                index = index,
                                isLive = liveVideoUrls.getOrNull(index).orEmpty().isNotBlank(),
                                checked = checked,
                                onCheckedChange = { on ->
                                    selected = if (on) selected + index else selected - index
                                },
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val allOn = urls.isNotEmpty() && selected.size == urls.size
                        TextButton(
                            text = if (allOn) "取消全选" else "全选",
                            onClick = {
                                selected = if (allOn) emptySet() else urls.indices.toSet()
                            },
                            enabled = urls.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "取消",
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "保存(${selected.size})",
                            onClick = {
                                onSave(selected.sorted())
                            },
                            enabled = selected.isNotEmpty(),
                            modifier = Modifier.weight(1.25f),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageGridCell(
    urls: List<String>,
    index: Int,
    isLive: Boolean,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val cacheKey = urls.firstOrNull().orEmpty()
    val thumbState by produceState<ThumbLoadState>(
        initialValue = ImageThumbLoader.cached(cacheKey)?.let { ThumbLoadState.Success(it) } ?: ThumbLoadState.Loading,
        key1 = cacheKey,
    ) {
        if (value is ThumbLoadState.Success) return@produceState
        val bitmap = withContext(Dispatchers.IO) { ImageThumbLoader.load(urls) }
        value = if (bitmap != null) ThumbLoadState.Success(bitmap) else ThumbLoadState.Failed
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.onSurface.copy(alpha = 0.08f))
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
    ) {
        when (val state = thumbState) {
            is ThumbLoadState.Success -> {
                Image(
                    bitmap = state.bitmap,
                    contentDescription = if (isLive) "动态图片 ${index + 1}" else "图片 ${index + 1}",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            ThumbLoadState.Failed -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "加载失败",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            ThumbLoadState.Loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(size = 18.dp)
                }
            }
        }

        if (isLive) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.58f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "动态",
                    fontSize = 10.sp,
                    color = Color.White,
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(28.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black.copy(alpha = 0.32f)),
            contentAlignment = Alignment.Center,
        ) {
            Checkbox(
                state = ToggleableState(checked),
                onClick = null,
            )
        }
        if (checked) {
            Box(
                Modifier
                    .fillMaxSize()
                    .border(2.dp, colors.primary, RoundedCornerShape(10.dp))
            )
        }
    }
}

private sealed interface ThumbLoadState {
    data object Loading : ThumbLoadState
    data object Failed : ThumbLoadState
    data class Success(val bitmap: ImageBitmap) : ThumbLoadState
}

/** 轻量缩略图加载器：自动尝试 CDN 备用地址，限制并发并下采样，避免加载失败或内存过高。 */
private object ImageThumbLoader {
    private val UA: String
        get() = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36 Kwai/${HookEnv.hostVersionName.ifEmpty { HostVersion.defaultVersionName }}"
    private const val MAX_THUMB_PX = 360
    private const val MAX_BYTES = 20 * 1024 * 1024

    private val cache = ConcurrentHashMap<String, ImageBitmap>()
    private val semaphore = Semaphore(6)

    fun cached(url: String): ImageBitmap? = cache[url]

    fun load(urls: List<String>): ImageBitmap? {
        val candidates = urls.filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) return null
        val primary = candidates.first()
        cache[primary]?.let { return it }
        semaphore.acquire()
        try {
            cache[primary]?.let { return it }
            for ((index, url) in candidates.withIndex()) {
                val bytes = runCatching { fetchBytes(url) }
                    .onFailure { MotionLog.w("fetch thumbnail failed mirror ${index + 1}/${candidates.size}: ${it.message}") }
                    .getOrNull() ?: continue
                val bitmap = decodeSampled(bytes)
                if (bitmap != null) {
                    val image = bitmap.asImageBitmap()
                    cache[primary] = image
                    return image
                }
                MotionLog.w("decode thumbnail failed: mirror ${index + 1}/${candidates.size} url=${url.take(120)}")
            }
            return null
        } catch (t: Throwable) {
            MotionLog.w("load thumbnail failed: ${t.message}")
            return null
        } finally {
            semaphore.release()
        }
    }

    private fun fetchBytes(url: String): ByteArray? {
        var currentUrl = url
        var redirects = 0
        while (redirects <= 6) {
            val conn = (URL(currentUrl).openConnection() as? HttpURLConnection) ?: return null
            conn.connectTimeout = 15_000
            conn.readTimeout = 25_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Referer", "https://www.kuaishou.com/")
            conn.setRequestProperty("Accept", "image/jpeg,image/png,image/webp,image/gif,*/*;q=0.1")
            conn.connect()
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) return null
                currentUrl = resolveLocation(currentUrl, location)
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) return null
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        }
        return null
    }

    private fun resolveLocation(base: String, location: String): String {
        val loc = location.trim()
        if (loc.startsWith("http://") || loc.startsWith("https://")) return loc
        if (loc.startsWith("//")) {
            val scheme = runCatching { UrlScheme.of(base) }.getOrDefault("https")
            return "$scheme:$loc"
        }
        return runCatching { java.net.URI(base).resolve(loc).toString() }
            .getOrElse { runCatching { Uri.parse(base).buildUpon().appendEncodedPath(loc).build().toString() }
                .getOrDefault(loc) }
    }

    private object UrlScheme {
        fun of(url: String): String = if (url.startsWith("http://")) "http" else "https"
    }

    private fun decodeSampled(bytes: ByteArray): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        var w = bounds.outWidth
        var h = bounds.outHeight
        while (w / sample > MAX_THUMB_PX || h / sample > MAX_THUMB_PX) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
            ?: decodeImageDecoderFallback(bytes)
    }

    private fun decodeImageDecoderFallback(bytes: ByteArray): android.graphics.Bitmap? {
        if (android.os.Build.VERSION.SDK_INT < 28) return null
        return runCatching {
            val source = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
            android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                if (w > 0 && h > 0) {
                    val maxSide = maxOf(w, h)
                    if (maxSide > MAX_THUMB_PX) {
                        val ratio = MAX_THUMB_PX.toFloat() / maxSide
                        decoder.setTargetSize(
                            (w * ratio).toInt().coerceAtLeast(1),
                            (h * ratio).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }
        }.getOrNull()
    }
}
