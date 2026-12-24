package com.wujing.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 雾镜主界面。
 *
 * 单 Activity + 多页面：封面 → 首页 → 选段 → 编辑 → 导出 → 关于。
 * 页面间共享同一份状态（素材、片段、参数、缓存），返回键逐级回退。
 */
class MainActivity : AppCompatActivity() {

    private enum class Screen { SPLASH, HOME, CLIP, EDITOR, EXPORT, PHOTO, ABOUT }

    private lateinit var processor: Processor
    private lateinit var store: FrameStore

    private var screen = Screen.SPLASH
    private val history = ArrayDeque<Screen>()

    private var videoUri: Uri? = null
    private var info: VideoInfo? = null
    private var startDs = 0
    private var endDs = 0
    private var params = BlendParams()
    private var currentMode = "clear"
    /** 视频去雾引擎：hybrid=物理-神经融合，dcp=纯物理 ARP-DCP（全分辨率）。 */
    private var videoEngine = "hybrid"
    /** 单次处理最多采样的帧数，选段估算与 runPass 必须用同一个值，避免界面提示与实际不一致。 */
    private val MAX_FRAMES = FrameSampling.MAX_FRAMES
    /** 视频引擎是否由场景识别自动决定。手动切换后置为 false。 */
    private var videoAuto = true
    /** 视频场景识别结果，用于界面说明。 */
    private var videoScene: SceneDetect.Result? = null
    /** 视频暗通道的暗部提亮。 */
    private var videoLift = 0.4f
    private var previewIndex = 0
    private var viewMode = "processed"
    private var lastExport: File? = null

    private var busy = false
    private var processJob: Job? = null
    private var exportJob: Job? = null
    private var benchmarkJob: Job? = null
    private var photoAnalyzeJob: Job? = null
    private var photoLoadJob: Job? = null
    private var photoSaveJob: Job? = null
    private var batchJob: Job? = null
    private var batchRunning = false
    /** 待批量处理的图片队列（>1 张时进入“首张试调定参 → 应用到全部”流程）。 */
    private var batchQueue: List<Uri> = emptyList()
    /** 批量/场景模式：false = 文旅创作（保留远景雾感），true = 巡检/行车透视（全量穿透增强）。 */
    private var inspectionScene = false
    private var cancelRequested = false
    private var progress = 0
    private var statusText = ""

    /** 当前正在跑的预览任务；同一时刻最多一个，见 [refreshPreview]。 */
    private var previewJob: Job? = null
    /** 预览请求序号：只允许最新一次请求把结果贴到界面上。 */
    private var previewSeq = 0
    /** 预览任务运行期间又来了新请求时置位，任务结束后据此补算一次。 */
    private var previewDirty = false

    private var photoRefreshJob: Job? = null
    private var photoRefreshSeq = 0
    private var photoRefreshDirty = false
    private var splashRunnable: Runnable? = null

    private var exportMaxLong = 1920
    private var keepAudio = true

    /** 推理画质档位：0 高清 640×192，1 均衡 448×128，2 极速 320×96。 */
    private var feedPreset = 1
    /** 是否启用关键帧复用（同一镜头内复用上一次推理结果）。 */
    private var keyReuse = true
    /** 分屏对比的分割线位置，0..1。 */
    private var splitRatio = 0.5f
    /** 导出并排对比视频（左原片、右处理结果）。 */
    private var exportSideBySide = false

    /** 照片会话：推理只做一次，之后调参只重新合成。 */
    private var photoSession: PhotoSession? = null
    private var photoParams = BlendParams()
    private var photoView = "processed"
    private var photoBusy = false
    private var currentPhotoMode = "clear"
    /** 照片去雾引擎：hybrid=物理-神经融合，model=纯神经 MCT，dcp=纯物理 ARP-DCP。 */
    private var photoEngine = "hybrid"
    /** 照片引擎是否由场景识别自动决定。 */
    private var photoAuto = true
    /** 照片场景识别结果，用于界面说明。 */
    private var photoScene: SceneDetect.Result? = null
    /** 照片推理分辨率档位：0 快速、1 标准、2 精细。 */
    private var photoRes = 1
    /** 当前照片的 Uri，换分辨率时需要重新推理。 */
    private var photoUri: Uri? = null
    /** 暗通道模式的暗部提亮，0..1。 */
    private var photoLift = 0.4f
    /** 选完图先显示的小图预览，模型跑完后再换成结果。 */
    private var photoPreviewBitmap: Bitmap? = null
    private var photoLoading = false

    private var ivPreview: ImageView? = null
    private var previewBitmap: Bitmap? = null
    private var modeChips: List<TextView> = emptyList()
    private var videoSliders: MutableMap<String, LinearLayout> = mutableMapOf()
    private var photoSliders: MutableMap<String, LinearLayout> = mutableMapOf()
    private var progressBar: ProgressBar? = null
    private var statusView: TextView? = null
    private var frameLabel: TextView? = null

    // 系统照片选择器：直接进相册，不出现文件浏览界面
    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) onVideoPicked(uri)
        }

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) onImagePicked(uri)
        }

    private val pickBatchImages =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
            if (uris.isNotEmpty()) {
                if (uris.size == 1) {
                    batchQueue = emptyList()
                    onImagePicked(uris[0])
                } else {
                    batchQueue = uris
                    currentPhotoMode = if (inspectionScene) "clear" else "natural"
                    photoParams = if (inspectionScene) BlendParams(1.0f, 0.0f, 0.85f, 2)
                    else (Processor.MODES["natural"] ?: BlendParams())
                    onImagePicked(uris[0])
                    toast("已选 ${uris.size} 张，请用第 1 张调好参数后点底部「批量对比」或「批量成片」")
                }
            }
        }

    private fun pickBatchFromGallery() {
        if (busy || photoBusy || photoLoading || batchJob?.isActive == true) {
            toast("当前任务仍在进行，请稍候")
            return
        }
        pickBatchImages.launch(
            androidx.activity.result.PickVisualMediaRequest(
                ActivityResultContracts.PickVisualMedia.ImageOnly
            )
        )
    }

    private fun pickVideoFromGallery() {
        if (busy) { toast("当前任务仍在进行，请稍候"); return }
        pickVideo.launch(
            androidx.activity.result.PickVisualMediaRequest(
                ActivityResultContracts.PickVisualMedia.VideoOnly
            )
        )
    }

    private fun pickImageFromGallery() {
        if (busy || photoBusy || photoLoading) { toast("当前任务仍在进行，请稍候"); return }
        batchQueue = emptyList()
        pickImage.launch(
            androidx.activity.result.PickVisualMediaRequest(
                ActivityResultContracts.PickVisualMedia.ImageOnly
            )
        )
    }

    // ------------------------------------------------------------ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        processor = Processor(this)
        // 工作缓存必须放在 filesDir：cacheDir 会被系统或应用更新随时清空，
        // 那样“继续编辑”和已处理结果会无声消失。
        val workDir = File(filesDir, "wujing_cache")
        store = FrameStore(workDir)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                back()
            }
        })
        render()

        val handledExternal = if (savedInstanceState == null) handleIncomingIntent(intent) else false

        lifecycleScope.launch {
            val recoveryFailed = withContext(Dispatchers.IO) {
                migrateCache(File(cacheDir, "wujing_cache"), workDir)
                var failed = false
                try {
                    CacheTransaction(workDir).recover { FrameStore(it).isComplete() }
                } catch (e: Exception) {
                    android.util.Log.e("wujing", "cache recovery failed", e)
                    failed = true
                }
                failed
            }
            if (isFinishing || isDestroyed) return@launch
            if (recoveryFailed) toast("上一份工程恢复未完成，请勿清理缓存")

            val hasMeta = withContext(Dispatchers.IO) {
                runCatching { store.isComplete() }.getOrDefault(false)
            }
            if (isFinishing || isDestroyed) return@launch
            if (hasMeta) {
                if (videoUri == null && screen != Screen.CLIP) {
                    store.srcUri?.let { runCatching { videoUri = Uri.parse(it) } }
                }
                previewIndex = 0
                if (screen == Screen.HOME) render()
                // 从缓存恢复时不重新处理，但场景识别要补上，否则自动路由没有依据
                val sc = withContext(Dispatchers.Default) { detectVideoScene() }
                if (!isFinishing && !isDestroyed && sc != null) {
                    videoScene = sc
                    applyVideoScene()
                    if (screen == Screen.HOME || screen == Screen.EDITOR || screen == Screen.EXPORT) {
                        render()
                    }
                }
            }
        }

        if (!handledExternal && screen == Screen.SPLASH) {
            val r = Runnable {
                if (!isFinishing && !isDestroyed && screen == Screen.SPLASH) {
                    screen = Screen.HOME
                    render()
                }
            }
            splashRunnable = r
            window.decorView.postDelayed(r, 1500)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun isSafeIncomingUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme == "content") return true
        if (scheme == "file") {
            val path = uri.path ?: return false
            return runCatching {
                val target = File(path).canonicalPath
                val appDir = File(applicationInfo.dataDir).canonicalPath
                target != appDir && !target.startsWith(appDir + File.separator)
            }.getOrDefault(false)
        }
        return false
    }

    private fun handleIncomingIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        val type = intent.type ?: ""
        when (action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return false
                if (!isSafeIncomingUri(uri)) return false
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: type
                return dispatchIncomingMedia(uri, mime)
            }
            Intent.ACTION_SEND -> {
                val uri = (if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }) ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return false
                if (!isSafeIncomingUri(uri)) return false
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: type
                return dispatchIncomingMedia(uri, mime)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val rawList: List<Uri> = (if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }) ?: buildList {
                    val clip = intent.clipData
                    if (clip != null) {
                        for (i in 0 until clip.itemCount) {
                            clip.getItemAt(i)?.uri?.let { add(it) }
                        }
                    }
                }
                val uris = rawList.filter { isSafeIncomingUri(it) }.take(20)
                if (uris.isEmpty()) return false
                val firstMime = runCatching { contentResolver.getType(uris[0]) }.getOrNull() ?: type
                if (!type.startsWith("image/") && !firstMime.startsWith("image/")) return false
                cancelSplashTimer()
                if (uris.size == 1) {
                    batchQueue = emptyList()
                    onImagePicked(uris[0])
                } else {
                    batchQueue = uris
                    currentPhotoMode = if (inspectionScene) "clear" else "natural"
                    photoParams = if (inspectionScene) BlendParams(1.0f, 0.0f, 0.85f, 2)
                    else (Processor.MODES["natural"] ?: BlendParams())
                    onImagePicked(uris[0])
                    toast("已导入 ${uris.size} 张，请用第 1 张调好参数后点底部批量导出")
                }
                return true
            }
            else -> return false
        }
    }

    private fun dispatchIncomingMedia(uri: Uri, mime: String): Boolean {
        return when {
            mime.startsWith("video/") -> {
                cancelSplashTimer()
                onVideoPicked(uri)
                true
            }
            mime.startsWith("image/") -> {
                cancelSplashTimer()
                batchQueue = emptyList()
                onImagePicked(uri)
                true
            }
            else -> false
        }
    }

    private fun cancelSplashTimer() {
        splashRunnable?.let { window.decorView.removeCallbacks(it) }
        splashRunnable = null
    }

    override fun onDestroy() {
        splashRunnable?.let { window.decorView.removeCallbacks(it) }
        splashRunnable = null
        ivPreview?.setImageDrawable(null)
        ivPreview = null
        val oldPreview = previewBitmap
        previewBitmap = null
        val oldPhotoPreview = photoPreviewBitmap
        photoPreviewBitmap = null
        val oldSession = photoSession
        photoSession = null

        val activeReaders = listOfNotNull(photoRefreshJob, photoSaveJob, batchJob, photoAnalyzeJob)
            .filter { it.isActive }
        if (activeReaders.isEmpty()) {
            oldPreview?.let { if (it !== oldSession?.full && it !== oldPhotoPreview && !it.isRecycled) it.recycle() }
            oldSession?.recycle()
            oldPhotoPreview?.let { if (!it.isRecycled) it.recycle() }
        } else {
            activeReaders.forEach { it.cancel() }
            var remaining = activeReaders.size
            val done = {
                val shouldRecycle = synchronized(this) {
                    remaining--
                    remaining <= 0
                }
                if (shouldRecycle) {
                    oldPreview?.let { if (it !== oldSession?.full && it !== oldPhotoPreview && !it.isRecycled) it.recycle() }
                    oldSession?.recycle()
                    oldPhotoPreview?.let { if (!it.isRecycled) it.recycle() }
                }
            }
            activeReaders.forEach { it.invokeOnCompletion { done() } }
        }
        super.onDestroy()
    }

    private fun releaseSessionWhenIdle(session: PhotoSession?, vararg jobs: Job?) {
        if (session == null) return
        val active = jobs.filterNotNull().filter { it.isActive }
        if (active.isEmpty()) {
            session.recycle()
            return
        }
        var remaining = active.size
        active.forEach { job ->
            job.invokeOnCompletion {
                synchronized(this) {
                    remaining--
                    if (remaining <= 0) session.recycle()
                }
            }
        }
    }

    private fun safeRecyclePreview(bmp: Bitmap?) {
        if (bmp != null && bmp !== photoSession?.full && bmp !== photoPreviewBitmap && !bmp.isRecycled) {
            bmp.recycle()
        }
    }

    private fun splitComposeAligned(orig: Bitmap, proc: Bitmap, ratio: Float): Bitmap {
        val left = if (orig.width == proc.width && orig.height == proc.height) orig
        else Bitmap.createScaledBitmap(orig, proc.width, proc.height, true)
        return try {
            Blender.splitCompose(left, proc, ratio)
        } finally {
            if (left !== orig && !left.isRecycled) left.recycle()
        }
    }

    // ------------------------------------------------------------ 导航

    private fun go(target: Screen) {
        if (screen != target) history.addLast(screen)
        screen = target
        render()
    }

    private fun render() {
        ivPreview = null
        progressBar = null
        statusView = null
        frameLabel = null
        modeChips = emptyList()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        if (screen != Screen.SPLASH) {
            val backAction: () -> Unit = { back() }
            root.addView(
                Ui.topBar(
                    this,
                    titleOf(screen),
                    if (history.isEmpty()) null else backAction,
                    if (screen == Screen.HOME) "关于" else null,
                    if (screen == Screen.HOME) ({ go(Screen.ABOUT) }) else null
                )
            )
        }

        when (screen) {
            Screen.SPLASH -> root.addView(splashView(), LinearLayout.LayoutParams(-1, -1))
            Screen.HOME -> root.addView(scroll(homeContent()), LinearLayout.LayoutParams(-1, 0, 1f))
            Screen.CLIP -> root.addView(scroll(clipContent()), LinearLayout.LayoutParams(-1, 0, 1f))
            Screen.EDITOR -> {
                root.addView(scroll(editorContent()), LinearLayout.LayoutParams(-1, 0, 1f))
                root.addView(editorBottomBar())
            }
            Screen.EXPORT -> root.addView(scroll(exportContent()), LinearLayout.LayoutParams(-1, 0, 1f))
            Screen.PHOTO -> {
                root.addView(scroll(photoContent()), LinearLayout.LayoutParams(-1, 0, 1f))
                root.addView(photoBottomBar())
            }
            Screen.ABOUT -> root.addView(scroll(aboutContent()), LinearLayout.LayoutParams(-1, 0, 1f))
        }

        setContentView(root)
        if (screen == Screen.EDITOR || screen == Screen.HOME) refreshPreview()
        if (screen == Screen.PHOTO) refreshPhoto()
        syncProgress()
    }

    private fun titleOf(s: Screen): String = when (s) {
        Screen.HOME -> "雾镜"
        Screen.CLIP -> "选择片段"
        Screen.EDITOR -> "编辑"
        Screen.EXPORT -> "导出"
        Screen.PHOTO -> "照片去雾"
        Screen.ABOUT -> "关于"
        Screen.SPLASH -> ""
    }

    private fun back() {
        val prevRefresh = photoRefreshJob
        val prevSave = photoSaveJob
        val prevBatch = batchJob
        val hasActiveTask = processJob?.isActive == true ||
            exportJob?.isActive == true ||
            benchmarkJob?.isActive == true ||
            photoLoadJob?.isActive == true ||
            photoAnalyzeJob?.isActive == true ||
            prevSave?.isActive == true ||
            prevBatch?.isActive == true ||
            batchRunning || busy || photoBusy || photoLoading
        if (hasActiveTask) {
            cancelRequested = true
            processJob?.cancel()
            exportJob?.cancel()
            benchmarkJob?.cancel()
            photoLoadJob?.cancel()
            photoAnalyzeJob?.cancel()
            prevSave?.cancel()
            prevBatch?.cancel()
            previewJob?.cancel()
            prevRefresh?.cancel()
            processJob = null
            exportJob = null
            benchmarkJob = null
            photoLoadJob = null
            photoAnalyzeJob = null
            photoSaveJob = null
            batchJob = null
            batchRunning = false
            busy = false
            photoBusy = false
            photoLoading = false
            toast("已停止当前任务")
        }
        if (screen == Screen.PHOTO) {
            batchQueue = emptyList()
            prevRefresh?.cancel()
            val oldPreview = previewBitmap
            previewBitmap = null
            safeRecyclePreview(oldPreview)
            val oldPhotoPreview = photoPreviewBitmap
            photoPreviewBitmap = null
            val oldSession = photoSession
            photoSession = null
            releaseSessionWhenIdle(oldSession, prevRefresh, prevSave, prevBatch)
            if (oldPhotoPreview != null && oldPhotoPreview !== oldSession?.full && !oldPhotoPreview.isRecycled) {
                oldPhotoPreview.recycle()
            }
        }
        if (history.isEmpty()) finish() else {
            screen = history.removeLast()
            render()
        }
    }

    private fun scroll(content: View): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        addView(content)
    }

    private fun page(vararg children: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 4),
            Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 28))
        children.forEach { addView(it) }
    }

    // ------------------------------------------------------------ 封面

    private fun splashView(): View {
        val frame = FrameLayout(this)
        frame.addView(ImageView(this).apply {
            setImageResource(R.drawable.cover_portrait)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, FrameLayout.LayoutParams(-1, -1))

        frame.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xF2060D12.toInt(), 0x55060D12, 0x00000000)
            )
        }, FrameLayout.LayoutParams(-1, -1))

        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(Ui.dp(this@MainActivity, 28), 0, Ui.dp(this@MainActivity, 28),
                Ui.dp(this@MainActivity, 56))
            addView(Ui.pillBadge(this@MainActivity, "AI 离线影像工作台"), LinearLayout.LayoutParams(-2, -2).apply {
                bottomMargin = Ui.dp(this@MainActivity, 12)
            })
            addView(TextView(this@MainActivity).apply {
                this.text = "雾镜"
                textSize = 42f
                letterSpacing = 0.12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
            })
            addView(TextView(this@MainActivity).apply {
                this.text = "让雾景可修复，也可保留"
                textSize = 15f
                setTextColor(0xE6F1F5F9.toInt())
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            })
            addView(TextView(this@MainActivity).apply {
                this.text = "全流程端侧推理 · 素材不上传 · 轻触进入 ›"
                textSize = 12f
                setTextColor(0x9994A3B8.toInt())
                setPadding(0, Ui.dp(this@MainActivity, 20), 0, 0)
            })
        }
        frame.addView(text, FrameLayout.LayoutParams(-1, -1))
        frame.setOnClickListener {
            screen = Screen.HOME
            render()
        }
        return frame
    }

    // ------------------------------------------------------------ 首页

    private fun homeContent(): View {
        val col = page()

        val banner = FrameLayout(this).apply {
            background = Ui.rounded(0xFF0B141A.toInt(), 24f, this@MainActivity, 0xFF263B4C.toInt())
            clipToOutline = true
        }
        banner.addView(ImageView(this).apply {
            setImageResource(R.drawable.cover_wide)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, FrameLayout.LayoutParams(-1, -1))
        banner.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xEB061117.toInt(), 0x78061117, 0x14061117)
            )
        }, FrameLayout.LayoutParams(-1, -1))
        banner.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ui.dp(this@MainActivity, 20), 0, Ui.dp(this@MainActivity, 20), 0)
            addView(Ui.pillBadge(this@MainActivity, "本地离线 · 零上传"), LinearLayout.LayoutParams(-2, -2).apply {
                bottomMargin = Ui.dp(this@MainActivity, 10)
            })
            addView(TextView(this@MainActivity).apply {
                text = "把雾，留在你想留的地方"
                textSize = 22f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
            })
            addView(TextView(this@MainActivity).apply {
                text = "DehazeFormer-MCT · Depth Anything V2 · 自研 ARP-DCP"
                textSize = 11.5f
                setTextColor(0xCC94A3B8.toInt())
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            })
        }, FrameLayout.LayoutParams(-1, -1))
        col.addView(banner, LinearLayout.LayoutParams(-1, Ui.dp(this, 210)))

        col.addView(Ui.spacer(this, 16))
        fun entryCard(
            title: String,
            sub: String,
            cta: String,
            cStart: Int,
            cEnd: Int,
            border: Int,
            onClick: () -> Unit
        ): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.gradientRounded(cStart, cEnd, 20f, this@MainActivity, border)
            setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 16),
                Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 16))
            isClickable = true
            setOnClickListener { onClick() }
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 16.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(TextView(this@MainActivity).apply {
                text = sub
                textSize = 12f
                setTextColor(Ui.MUTED)
                setPadding(0, Ui.dp(this@MainActivity, 4), 0, Ui.dp(this@MainActivity, 14))
            })
            addView(Ui.pillBadge(this@MainActivity, cta), LinearLayout.LayoutParams(-2, -2))
        }

        col.addView(
            Ui.row(
                this, 12,
                entryCard(
                    "视频去雾", "片段裁剪 · 深度分区", "导入视频 ›",
                    0xFF132D35.toInt(), 0xFF0E1B24.toInt(), 0xFF255A66.toInt()
                ) { pickVideoFromGallery() },
                entryCard(
                    "照片去雾", "单张精修 · 实时分屏", "导入照片 ›",
                    0xFF182334.toInt(), 0xFF111924.toInt(), 0xFF2D415E.toInt()
                ) { pickImageFromGallery() }
            )
        )

        col.addView(Ui.spacer(this, 16))
        col.addView(Ui.section(this, "双场景批量工作台"))
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.card(this).apply {
            addView(Ui.segment(
                this@MainActivity,
                listOf("文旅创作（留雾）", "巡检 / 行车透视"),
                if (inspectionScene) 1 else 0
            ) { idx ->
                inspectionScene = (idx == 1)
                currentMode = if (inspectionScene) "clear" else "natural"
                currentPhotoMode = currentMode
                params = if (inspectionScene) BlendParams(1.0f, 0.0f, 0.85f, 2)
                else (Processor.MODES["natural"] ?: BlendParams())
                photoParams = params.copy()
                render()
            })
            addView(Ui.body(
                this@MainActivity,
                if (inspectionScene)
                    "面向无人机巡检与雾天行车取证：关闭远景留雾，开启全量物理-神经穿透增强，支持多选批量出片。"
                else
                    "面向户外摄影与文旅创作：前景清晰、远景保留层次薄雾，支持多选图集一键离线批处理。"
            ).apply {
                setPadding(0, Ui.dp(this@MainActivity, 10), 0, Ui.dp(this@MainActivity, 12))
            })
            addView(Ui.action(this@MainActivity, "多选照片批量去雾（最多 20 张）", false) {
                pickBatchFromGallery()
            })
            val pb = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = this@MainActivity.progress
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1F2F3D.toInt())
                visibility = if (batchJob?.isActive == true) View.VISIBLE else View.GONE
            }
            if (screen == Screen.HOME) progressBar = pb
            addView(pb, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = Ui.dp(this@MainActivity, 10)
            })
            if (batchJob?.isActive == true || statusText.startsWith("批量")) {
                val st = Ui.caption(this@MainActivity, statusText).apply {
                    setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
                }
                if (screen == Screen.HOME) statusView = st
                addView(st)
            }
        })

        if (store.count > 0) {
            col.addView(Ui.spacer(this, 20))
            col.addView(Ui.section(this, "上次处理"))
            col.addView(Ui.spacer(this, 10))
            col.addView(Ui.card(this).apply {
                addView(TextView(this@MainActivity).apply {
                    text = "${store.count} 帧 · ${Ui.fmtDuration((store.timesUs.lastOrNull() ?: 0L) / 1000)} 秒 · 切镜 ${store.cuts.size} 处"
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Ui.TEXT)
                })
                addView(TextView(this@MainActivity).apply {
                    text = "${store.width}×${store.height} · 缓存 ${Ui.fmtSize(store.sizeBytes())}"
                    textSize = 12f
                    setTextColor(Ui.MUTED)
                    setPadding(0, Ui.dp(this@MainActivity, 4), 0, Ui.dp(this@MainActivity, 12))
                })
                addView(Ui.row(
                    this@MainActivity, 8,
                    Ui.mini(this@MainActivity, "继续编辑") { go(Screen.EDITOR) },
                    Ui.mini(this@MainActivity, "导出") { go(Screen.EXPORT) },
                    Ui.mini(this@MainActivity, "清理") { confirmClear() }
                ))
            })
        }

        col.addView(Ui.spacer(this, 20))
        col.addView(Ui.section(this, "三步出片"))
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.card(this).apply {
            val steps = listOf(
                "1" to "导入手机拍摄的雾景视频或照片",
                "2" to "选段并离线修复，自动识别昼夜场景",
                "3" to "调节清晰度与远景雾感，导出成片"
            )
            steps.forEachIndexed { i, (num, s) ->
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, Ui.dp(this@MainActivity, if (i == 0) 0 else 10), 0, 0)
                    addView(TextView(this@MainActivity).apply {
                        text = num
                        textSize = 11.5f
                        gravity = Gravity.CENTER
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(Ui.BRAND)
                        background = Ui.rounded(Ui.BRAND_SOFT, 999f, this@MainActivity, 0xFF234E59.toInt())
                    }, LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 24), Ui.dp(this@MainActivity, 24)).apply {
                        marginEnd = Ui.dp(this@MainActivity, 10)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = s
                        textSize = 13.5f
                        setTextColor(if (i == 0) Ui.TEXT else Ui.MUTED)
                    })
                })
            }
        })
        return col
    }

    // ------------------------------------------------------------ 选段

    private fun clipContent(): View {
        val col = page()
        val i = info

        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = i?.let { "${it.width}×${it.height} · ${Ui.fmtDuration(it.durationMs)} 秒" }
                    ?: "尚未选择视频"
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(TextView(this@MainActivity).apply {
                text = when {
                    i == null -> "从相册选择一段雾景片段开始"
                    i.hasAudio -> "含音轨，导出时可保留原声"
                    else -> "无音轨"
                }
                textSize = 12f
                setTextColor(Ui.MUTED)
                setPadding(0, Ui.dp(this@MainActivity, 4), 0, 0)
            })
            addView(Ui.spacer(this@MainActivity, 12))
            addView(Ui.action(
                this@MainActivity,
                if (i == null) "从相册选择视频" else "重新选择视频",
                i == null
            ) { pickVideoFromGallery() })
        })

        if (i != null) {
            col.addView(Ui.spacer(this, 18))
            col.addView(Ui.section(this, "片段范围"))
            col.addView(Ui.spacer(this, 10))
            col.addView(Ui.card(this).apply {
                val range = TextView(this@MainActivity).apply {
                    text = "${startDs / 10.0} – ${endDs / 10.0} 秒"
                    textSize = 20f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Ui.BRAND)
                }
                addView(range)
                addView(TextView(this@MainActivity).apply {
                    text = "起点"
                    textSize = 12f
                    setTextColor(Ui.MUTED)
                    setPadding(0, Ui.dp(this@MainActivity, 14), 0, 0)
                })
                var estView: TextView? = null
                fun refreshEstimate() {
                    val ideal = FrameSampling.idealCount((endDs - startDs) * 100L, i.sourceFps)
                    estView?.text = estimateText(ideal.coerceAtMost(MAX_FRAMES), ideal > MAX_FRAMES)
                }
                addView(SeekBar(this@MainActivity).apply {
                    max = (i.durationMs / 100).toInt().coerceAtLeast(1)
                    progress = startDs
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {}
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {
                            val minGap = minOf(5, (i.durationMs / 100).toInt().coerceAtLeast(1))
                            startDs = (sb?.progress ?: 0).coerceIn(0, (endDs - minGap).coerceAtLeast(0))
                            range.text = "${startDs / 10.0} – ${endDs / 10.0} 秒"
                            sb?.progress = startDs
                            refreshEstimate()
                        }
                    })
                })
                addView(TextView(this@MainActivity).apply {
                    text = "终点"
                    textSize = 12f
                    setTextColor(Ui.MUTED)
                })
                addView(SeekBar(this@MainActivity).apply {
                    max = (i.durationMs / 100).toInt().coerceAtLeast(1)
                    progress = endDs
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {}
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {
                            val maxDs = (i.durationMs / 100).toInt().coerceAtLeast(1)
                            val minGap = minOf(5, maxDs)
                            endDs = (sb?.progress ?: 0).coerceIn((startDs + minGap).coerceAtMost(maxDs), maxDs)
                            range.text = "${startDs / 10.0} – ${endDs / 10.0} 秒"
                            sb?.progress = endDs
                            refreshEstimate()
                        }
                    })
                })
                val ideal0 = FrameSampling.idealCount((endDs - startDs) * 100L, i.sourceFps)
                addView(TextView(this@MainActivity).apply {
                    text = estimateText(ideal0.coerceAtMost(MAX_FRAMES), ideal0 > MAX_FRAMES)
                    estView = this
                    textSize = 12f
                    setTextColor(Ui.HINT)
                    setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
                })
            })

            col.addView(Ui.spacer(this, 18))
            col.addView(Ui.section(this, "处理方式"))
            col.addView(Ui.spacer(this, 10))
            col.addView(Ui.segment(this, listOf("关键帧加速", "逐帧精修"), if (keyReuse) 0 else 1) { k ->
                keyReuse = k == 0
                render()
            })
            col.addView(Ui.spacer(this, 6))
            col.addView(Ui.caption(this, if (keyReuse)
                "同一镜头内画面变化不大时复用上一次结果，细节仍取自当前帧；约省七成时间。"
            else
                "每一帧都跑模型，最慢也最稳，适合运动剧烈的素材。"))

            col.addView(Ui.spacer(this, 18))
            col.addView(Ui.section(this, "处理画质"))
            col.addView(Ui.spacer(this, 10))
            col.addView(Ui.segment(this, listOf("高清", "均衡", "极速"), feedPreset) { i ->
                feedPreset = i
                render()
            })
            col.addView(Ui.spacer(this, 6))
            col.addView(Ui.caption(this, "分辨率越低越快，模糊部分由原片细节回填补偿。"))

            col.addView(Ui.spacer(this, 18))
            col.addView(Ui.action(this, "开始处理", true) { startProcess() })
            col.addView(Ui.spacer(this, 12))
            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1F2F3D.toInt())
                visibility = if (busy) View.VISIBLE else View.GONE
            }
            progressBar = pb
            col.addView(pb)
            val st = Ui.body(this, statusText.ifEmpty { "处理只在本机进行，中途可退出，缓存会保留" })
            statusView = st
            col.addView(st)
        }
        return col
    }

    // ------------------------------------------------------------ 编辑

    private fun editorContent(): View {
        val col = page()

        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = Ui.rounded(Ui.PREVIEW_BG, 16f, this@MainActivity, Ui.LINE)
            clipToOutline = true
        }
        ivPreview = iv
        // 预览框按素材画幅算高度，避免上下出现大片空白
        val aspect = if (store.width > 0 && store.height > 0)
            store.width.toFloat() / store.height else 16f / 9f
        val availW = resources.displayMetrics.widthPixels - Ui.dp(this, 32)
        val previewH = (availW / aspect).toInt()
            .coerceIn(Ui.dp(this, 130), Ui.dp(this, 300))
        col.addView(iv, LinearLayout.LayoutParams(-1, previewH))
        previewBitmap?.let { if (!it.isRecycled) iv.setImageBitmap(it) }
        attachPreviewGestures(iv, isPhoto = false)
        col.addView(Ui.caption(
            this,
            if (viewMode == "split") "手势提示：在画面上左右滑动可直接拖移分割线"
            else "手势提示：按住画面对比原片，松手恢复"
        ).apply {
            setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
        })
        val perf = perfLine()
        if (perf.isNotEmpty()) {
            // 与预览卡拉开间距并允许换行，避免文字紧贴卡片下沿看起来被压住
            col.addView(TextView(this).apply {
                text = perf
                textSize = 12f
                setTextColor(Ui.MUTED)
                maxLines = 2
                setPadding(0, Ui.dp(this@MainActivity, 10), 0, Ui.dp(this@MainActivity, 2))
            })
        }

        col.addView(Ui.spacer(this, 12))
        val modes = listOf("原片", "处理后", "深度分区")
        // 分屏/热力图视图不属于三段之一，此时不高亮任何一段
        val modeIndex = when (viewMode) {
            "original" -> 0
            "depth" -> 2
            "processed" -> 1
            else -> -1
        }
        col.addView(Ui.segment(this, modes, modeIndex) { idx ->
            viewMode = when (idx) {
                0 -> "original"
                2 -> "depth"
                else -> "processed"
            }
            render()
        })

        col.addView(Ui.spacer(this, 8))
        col.addView(Ui.row(
            this, 8,
            Ui.chip(this, "分屏对比", viewMode == "split") { viewMode = "split"; render() },
            Ui.chip(this, "分区强度", viewMode == "weights") { viewMode = "weights"; render() }
        ))
        if (viewMode == "split") {
            col.addView(Ui.spacer(this, 4))
            col.addView(Ui.sliderRow(this, "分割线位置（左侧原片）", 100,
                (splitRatio * 100).toInt(), { "$it%" }) { v ->
                splitRatio = (v / 100f).coerceIn(0.05f, 0.95f)
                refreshPreview()
            })
        } else if (viewMode == "weights") {
            col.addView(Ui.caption(this, "偏蓝=保留原片雾感，偏橙=去雾力度大。"))
        }

        col.addView(Ui.spacer(this, 12))
        val fl = Ui.label(this, frameLabelText())
        frameLabel = fl
        col.addView(fl)
        col.addView(SeekBar(this).apply {
            max = (store.count - 1).coerceAtLeast(0)
            progress = previewIndex
            Ui.styleSeekBar(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    frameLabel?.text = frameLabelText(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    previewIndex = sb?.progress ?: 0
                    refreshPreview()
                }
            })
        })

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "去雾引擎"))
        col.addView(Ui.spacer(this, 10))
        val vIdx = if (videoEngine == "dcp") 1 else 0
        col.addView(Ui.segment(this, listOf("物理融合", "纯物理 ARP-DCP"), vIdx) { i ->
            videoAuto = (i == 0)
            videoEngine = if (i == 0) "hybrid" else "dcp"
            if (videoEngine == "dcp" && (viewMode == "depth" || viewMode == "weights")) {
                viewMode = "processed"
            }
            render()
        })
        col.addView(Ui.spacer(this, 6))
        col.addView(Ui.caption(this, videoEngineNote()))
        if (videoEngine == "dcp") {
            col.addView(Ui.sliderRow(this, "暗部提亮", 100, (videoLift * 100).toInt(),
                { "$it" }) { v ->
                videoLift = v / 100f
                refreshPreview()
            })
        }

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "创作模式"))
        col.addView(Ui.spacer(this, 10))
        val chips = listOf("clear", "natural", "misty").map { key ->
            Ui.chip(this, Processor.MODE_LABELS[key] ?: key, currentMode == key) {
                applyMode(key)
            }
        }
        modeChips = chips
        col.addView(Ui.row(this, 8, *chips.toTypedArray()))

        col.addView(Ui.spacer(this, 18))
        videoSliders = mutableMapOf()
        col.addView(Ui.card(this).apply {
            addView(Ui.sliderRow(this@MainActivity, "整体清晰度", 100, (params.strength * 100).toInt(),
                { "$it" }) { v ->
                params = params.copy(strength = v / 100f); markVideoCustom(); refreshPreview()
            }.also { videoSliders["strength"] = it })
            // 暗通道逐像素求解，不经过深度分区、模型输出与跨帧平滑，这三项对它无效
            if (videoEngine != "dcp") {
                addView(Ui.sliderRow(this@MainActivity, "远景雾感保留", 100, (params.farKeep * 100).toInt(),
                    { "$it" }) { v ->
                    params = params.copy(farKeep = v / 100f); markVideoCustom(); refreshPreview()
                }.also { videoSliders["far"] = it })
                addView(Ui.sliderRow(this@MainActivity, "细节回填", 100, (params.detail * 100).toInt(),
                    { "$it" }) { v ->
                    params = params.copy(detail = v / 100f); markVideoCustom(); refreshPreview()
                }.also { videoSliders["detail"] = it })
                addView(Ui.sliderRow(this@MainActivity, "镜头内稳定", 3, params.smoothLevel,
                    { listOf("关", "弱", "中", "强")[it.coerceIn(0, 3)] }) { v ->
                    params = params.copy(smoothLevel = v)
                    markVideoCustom()
                }.also { videoSliders["smooth"] = it })
            }
        })

        col.addView(Ui.spacer(this, 12))
        col.addView(Ui.caption(this, "深度分区只用于判断远近，不代表真实距离；稳定档位在导出时生效。"))
        return col
    }

    private fun editorBottomBar(): View = Ui.bottomBarContainer(this).apply {
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 10),
                Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 16))
            addView(Ui.action(this@MainActivity, "返回首页", false) { go(Screen.HOME) },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 10), 1))
            addView(Ui.action(this@MainActivity, "导出成片", true) { go(Screen.EXPORT) },
                LinearLayout.LayoutParams(0, -2, 1.4f))
        })
    }

    /** 推理像素预算，按画幅比例再分配成具体尺寸。 */
    private fun feedBudget(): Int = when (feedPreset) {
        0 -> 640 * 192
        2 -> 320 * 96
        else -> 448 * 128
    }

    private fun feedDims(): Pair<Int, Int> {
        val i = info ?: return when (feedPreset) {
            0 -> 640 to 192
            2 -> 320 to 96
            else -> 448 to 128
        }
        val rotated = i.height > i.width * 1.05f
        val aw = if (rotated) i.height else i.width
        val ah = if (rotated) i.width else i.height
        return VideoFrames.fitFeed(aw, ah, feedBudget())
    }

    /** 单帧耗时估算，基于真机实测值。 */
    private fun secPerFrame(): Double = when (feedPreset) {
        0 -> 2.7
        2 -> 0.7
        else -> 1.25
    }

    /** 关键帧复用时只有约四分之一的帧需要跑模型，其余只解码与存盘。 */
    private fun estimateSeconds(frames: Int): Double {
        val infer: Double = if (keyReuse) frames * 0.3 else frames.toDouble()
        return infer * secPerFrame() + frames * 0.12
    }

    private fun estimateText(frames: Int, capped: Boolean = false): String {
        val sec = estimateSeconds(frames)
        val human = if (sec < 60) "约 ${sec.toInt()} 秒"
        else "约 ${Math.round(sec / 60)} 分钟"
        val note = if (capped) "（超出部分按单次上限 $MAX_FRAMES 帧均匀采样）" else ""
        return "约 $frames 帧 · 预计处理 $human$note"
    }

    private fun frameLabelText(index: Int = previewIndex): String {
        if (store.count <= 0) return "没有可用帧"
        val t = store.timesUs.getOrNull(index) ?: 0L
        return "第 ${index + 1} / ${store.count} 帧 · ${Ui.fmtDuration(t / 1000)} 秒"
    }

    // ------------------------------------------------------------ 导出

    private fun exportContent(): View {
        val col = page()

        val size = scaledLong(store.width, store.height)
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "成片设置"
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(TextView(this@MainActivity).apply {
                text = "${size.first}×${size.second} · ${Ui.fmtDuration((store.count * 1000L / maxOf(store.fps, 1f)).toLong())} 秒 · ${String.format(Locale.US, "%.1f", store.fps)} fps"
                textSize = 12.5f
                setTextColor(Ui.MUTED)
                setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
            })
        })

        val perf = perfLine()
        if (perf.isNotEmpty()) {
            col.addView(Ui.spacer(this, 12))
            col.addView(Ui.card(this).apply {
                addView(TextView(this@MainActivity).apply {
                    text = "本次处理实测"
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Ui.TEXT)
                })
                addView(Ui.body(this@MainActivity, perf).apply {
                    setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
                })
                addView(Ui.caption(this@MainActivity, paramSummary()).apply {
                    setPadding(0, Ui.dp(this@MainActivity, 4), 0, 0)
                })
            })
        }

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "导出内容"))
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.segment(this, listOf("处理成片", "并排对比"), if (exportSideBySide) 1 else 0) { k ->
            exportSideBySide = k == 1
            render()
        })
        col.addView(Ui.spacer(this, 6))
        col.addView(Ui.caption(this, if (exportSideBySide)
            "左半原片、右半雾镜结果并排导出，可直接用于演示与评测。"
        else
            "只导出处理后的成片。"))

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "分辨率上限"))
        col.addView(Ui.spacer(this, 10))
        val options = listOf(0, 1920, 1280)
        val labels = listOf("原尺寸", "1080P", "720P")
        val idx = options.indexOf(exportMaxLong).let { if (it < 0) 1 else it }
        col.addView(Ui.segment(this, labels, idx) { i ->
            exportMaxLong = options[i]
            render()
        })

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "声音"))
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.row(
            this, 8,
            Ui.chip(this, "保留原声", keepAudio) { keepAudio = true; render() },
            Ui.chip(this, "静音导出", !keepAudio) { keepAudio = false; render() }
        ))

        col.addView(Ui.spacer(this, 22))
        col.addView(Ui.action(this, "开始导出", true) { startExport() })
        col.addView(Ui.spacer(this, 12))
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = this@MainActivity.progress
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1F2F3D.toInt())
            visibility = if (busy) View.VISIBLE else View.GONE
        }
        progressBar = pb
        col.addView(pb)
        val st = Ui.body(this, statusText.ifEmpty { "导出在本机完成，不消耗流量" })
        statusView = st
        col.addView(st)

        val f = lastExport
        if (f != null && f.exists()) {
            col.addView(Ui.spacer(this, 20))
            col.addView(Ui.section(this, "最近导出"))
            col.addView(Ui.spacer(this, 10))
            col.addView(Ui.card(this).apply {
                addView(TextView(this@MainActivity).apply {
                    text = f.name
                    textSize = 13f
                    setTextColor(Ui.TEXT)
                })
                addView(TextView(this@MainActivity).apply {
                    text = Ui.fmtSize(f.length())
                    textSize = 11.5f
                    setTextColor(Ui.HINT)
                    setPadding(0, Ui.dp(this@MainActivity, 2), 0, Ui.dp(this@MainActivity, 12))
                })
                addView(Ui.row(
                    this@MainActivity, 8,
                    Ui.mini(this@MainActivity, "播放") { playExport(f) },
                    Ui.mini(this@MainActivity, "存相册") { saveToGallery(f) },
                    Ui.mini(this@MainActivity, "分享") { shareExport(f) }
                ))
            })
        }
        return col
    }

    /** 按长边上限等比缩放，返回偶数尺寸（编码器要求）。 */
    private fun scaledLong(w: Int, h: Int): Pair<Int, Int> {
        val long = maxOf(w, h)
        if (exportMaxLong == 0 || long <= exportMaxLong) return w to h
        val s = exportMaxLong.toFloat() / long
        return ((w * s).toInt() and 1.inv()) to ((h * s).toInt() and 1.inv())
    }

    // ------------------------------------------------------------ 关于

    private fun aboutContent(): View {
        val col = page()

        col.addView(ImageView(this).apply {
            setImageResource(R.drawable.cover_portrait)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(0, 18f, this@MainActivity)
            clipToOutline = true
        }, LinearLayout.LayoutParams(-1, Ui.dp(this, 140)))

        col.addView(Ui.spacer(this, 16))
        col.addView(TextView(this@MainActivity).apply {
            text = "雾镜 " + versionName()
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Ui.TEXT)
        })
        col.addView(TextView(this@MainActivity).apply {
            text = "全离线、可解释、可控雾感的移动端 AI 影像工作台"
            textSize = 13f
            setTextColor(Ui.MUTED)
            setPadding(0, Ui.dp(this@MainActivity, 4), 0, 0)
        })

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "它解决什么问题"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(Ui.body(this@MainActivity, "全局拉对比度会让近景过硬，逐帧增强可能闪烁，一键去雾又可能把想保留的薄雾一起抹掉。雾镜把「清晰度」和「远景雾感」拆成两个可调项，并按深度区分前后景。").apply {
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            })
        })


        col.addView(Ui.spacer(this, 12))
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "隐私"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(Ui.body(this@MainActivity, "推理与合成全部在本机完成，应用未申请网络权限，视频不会离开设备。").apply {
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            })
        })

        col.addView(Ui.spacer(this, 12))
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "模型与开源许可"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(Ui.body(
                this@MainActivity,
                "• DehazeFormer-MCT（MIT 许可）：256×256 曲线预测 + 全分辨率映射去雾\n" +
                    "• Depth Anything V2 Small（Apache-2.0 许可）：单目相对深度估计\n" +
                    "• 自研 ARP-DCP 算法：多尺度主动辐射微扰暗通道"
            ).apply {
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, 0)
            })
        })

        col.addView(Ui.spacer(this, 12))
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "实机性能测试"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(Ui.body(this@MainActivity, "在当前设备上测 3 档分辨率 × 2 种后端的单帧耗时，用来决定处理画质。").apply {
                setPadding(0, Ui.dp(this@MainActivity, 8), 0, Ui.dp(this@MainActivity, 12))
            })
            addView(Ui.action(this@MainActivity, "运行测试", false) { runBenchmark() })
        })

        col.addView(Ui.spacer(this, 12))
        col.addView(Ui.card(this).apply {
            addView(TextView(this@MainActivity).apply {
                text = "处理缓存"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Ui.TEXT)
            })
            addView(Ui.body(this@MainActivity, "${store.count} 帧 · ${Ui.fmtSize(store.sizeBytes())}").apply {
                setPadding(0, Ui.dp(this@MainActivity, 6), 0, Ui.dp(this@MainActivity, 12))
            })
            addView(Ui.action(this@MainActivity, "清理缓存", false, store.count > 0) { confirmClear() })
        })

        col.addView(Ui.spacer(this, 20))
        return col
    }

    // ------------------------------------------------------------ 素材

    private fun onVideoPicked(uri: Uri) {
        if (busy || processJob?.isActive == true || exportJob?.isActive == true || batchRunning) {
            toast("当前任务仍在进行，请稍候")
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { VideoFrames.probe(applicationContext, uri) }
            }
            if (isFinishing || isDestroyed) return@launch
            result
                .onSuccess { i ->
                    runCatching {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    videoUri = uri
                    info = i
                    val durDs = (i.durationMs / 100).toInt().coerceAtLeast(1)
                    startDs = 0
                    endDs = minOf(durDs, 50)
                    screen = Screen.CLIP
                    history.clear()
                    history.addLast(Screen.HOME)
                    render()
                }
                .onFailure { e ->
                    // 面向用户只说人话；技术原因留给日志
                    android.util.Log.w("wujing", "decode failed: ${e.message}")
                    toast("这个视频解码不了，换一个试试")
                }
        }
    }

    // ------------------------------------------------------------ 处理

    private fun startProcess() {
        if (busy || processJob?.isActive == true) { toast("当前任务仍在进行"); return }
        val uri = videoUri ?: run { toast("请先导入视频"); return }
        if (endDs <= startDs) { toast("片段过短"); return }
        // 在主线程冻结配置，处理中拖动控件不会改变这次任务。
        val startMs = startDs * 100L
        val endMs = endDs * 100L
        val (fw, fh) = feedDims()
        val keyGap = if (keyReuse) 4 else 0
        val hadPrevious = store.count > 0
        busy = true
        cancelRequested = false
        progress = 0
        statusText = "准备中…"
        syncProgress()
        processJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            // 每次任务独立目录，避免重复任务互相清理。
            val tmpDir = File(filesDir, "wujing_cache_tmp_" + java.util.UUID.randomUUID())
            var committed = false
            try {
                val tmpStore = FrameStore(tmpDir)
                val sc = withContext(Dispatchers.Default) {
                    val taskContext = coroutineContext
                    processor.runPass(
                        uri, startMs, endMs, MAX_FRAMES, tmpStore, fw, fh,
                        DclEngine.Backend.CPU, keyGap,
                        checkActive = { taskContext.ensureActive() }
                    ) { p, s ->
                        runOnUiThread {
                            if (processJob === myJob && !cancelRequested && busy && !isFinishing && !isDestroyed) {
                                progress = (p * 100).toInt()
                                statusText = s
                                syncProgress()
                            }
                        }
                    }
                    taskContext.ensureActive()
                    check(tmpStore.isComplete()) { "新工程缓存不完整" }
                    val result = detectVideoScene(tmpStore)
                    taskContext.ensureActive()
                    result
                }
                coroutineContext.ensureActive()
                // 提交阶段不挂起：返回/取消事件不能插入两次目录改名之间。
                withContext(NonCancellable + Dispatchers.IO) {
                    CacheTransaction(store.dir).commit(tmpDir) { FrameStore(it).isComplete() }
                }
                committed = true
                check(withContext(Dispatchers.IO) { store.loadMeta() }) { "工程元数据读取失败" }
                if (processJob !== myJob || isFinishing || isDestroyed) return@launch
                previewIndex = 0
                viewMode = "processed"
                busy = false
                videoScene = sc
                applyVideoScene()
                statusText = "处理完成：${store.count} 帧，切镜 ${store.cuts.size} 处" +
                    if (sc != null) "，识别为${sc.kind.label}" else ""
                toast("处理完成，可以调节效果了")
                screen = Screen.EDITOR
                history.clear()
                history.addLast(Screen.HOME)
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.e("wujing", "processing failed", e)
                if (processJob === myJob && !isFinishing && !isDestroyed) {
                    busy = false
                    statusText = if (committed) "工程已保存，但页面加载失败，请重启后继续" else
                        "本次处理失败，旧工程或备份未删除，请重试"
                    syncProgress()
                    toast(statusText)
                }
            } finally {
                // 只清理本次临时目录，绝不清理正式工程或备份。
                withContext(NonCancellable + Dispatchers.IO) {
                    tmpDir.deleteRecursively()
                }
                if (processJob === myJob) {
                    busy = false
                    cancelRequested = false
                    processJob = null
                }
            }
        }
    }

    // ------------------------------------------------------------ 预览

    /**
     * 刷新预览。
     *
     * 拖动滑杆会连续触发这里，而单帧预览在低端机上要一两秒。策略是"只算最新的一份"：
     * 已经在算的时候不另起任务，只记一个 dirty 标记，等当前任务结束再按最新参数补一次。
     * 这样既不会把一堆过期任务堆在 CPU 上，也不会出现"参数已经变了、画面还是旧的"——
     * 每次请求都会占用一个新序号，旧任务无论算多久，回来时序号已经落后，结果直接丢掉。
     */
    private fun refreshPreview() {
        if (store.count <= 0) return
        val iv = ivPreview ?: return
        val seq = ++previewSeq
        if (previewJob?.isActive == true) {
            // 已有预览在算。不取消它：取消只能停在挂起点，正在跑的原生像素循环
            // 依然会把这一帧算完，取消反而多一次无意义的位图分配。
            previewDirty = true
            return
        }
        val idx = previewIndex.coerceIn(0, store.count - 1)
        val mode = viewMode
        val p = params
        previewDirty = false
        previewJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            try {
                val engine = videoEngine
                val lift = videoLift
                val night = videoScene?.kind == SceneDetect.Kind.NIGHT
                val bmp: Bitmap? = withContext(Dispatchers.Default) {
                    if (engine == "dcp") {
                        // 暗通道不需要深度，逐帧全分辨率求解
                        when (mode) {
                            "original" -> processor.originalOne(store, idx)
                            "split" -> processor.splitDcpOne(store, idx, p, splitRatio, lift, night)
                            else -> processor.dcpOne(store, idx, p, lift, night)
                        }
                    } else {
                        when (mode) {
                            "original" -> processor.originalOne(store, idx)
                            "depth" -> processor.depthOne(store, idx)
                            "weights" -> processor.weightMapOne(store, idx, p)
                            "split" -> processor.splitOne(store, idx, p, splitRatio)
                            else -> processor.renderOne(store, idx, p)
                        }
                    }
                }
                if (bmp == null) return@launch
                if (ivPreview === iv && seq == previewSeq) {
                    val old = previewBitmap
                    previewBitmap = bmp
                    iv.setImageBitmap(bmp)
                    if (old !== bmp) safeRecyclePreview(old)
                } else {
                    // 过期结果：界面已经被更新的参数接管，这张图没人要了。
                    // 不回收的话，连续拖滑杆会积一串全尺寸位图。
                    safeRecyclePreview(bmp)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 预览失败不打断编辑，保留上一帧
            } finally {
                if (previewJob === myJob) {
                    previewJob = null
                    if (previewDirty && !isFinishing && !isDestroyed) {
                        previewDirty = false
                        refreshPreview()
                    }
                }
            }
        }
    }

    /** 只负责芯片高亮，参数与滑杆由调用方同步，避免两条状态各自漂移。 */
    private fun paintChips(chips: List<TextView>, active: String?) {
        chips.forEachIndexed { i, tv ->
            val key = listOf("clear", "natural", "misty")[i]
            val on = key == active
            tv.setTextColor(if (on) 0xFF5EEAD4.toInt() else 0xFFCBD5E1.toInt())
            tv.background = Ui.rounded(
                if (on) 0xFF153840.toInt() else Ui.SURFACE,
                12f, this,
                if (on) Ui.BRAND else Ui.LINE
            )
        }
    }

    /** 把内部参数写回滑杆与数值标签（含稳定档位）。 */
    private fun syncVideoSliders() {
        videoSliders["strength"]?.let { Ui.setSlider(it, (params.strength * 100).toInt()) }
        videoSliders["far"]?.let { Ui.setSlider(it, (params.farKeep * 100).toInt()) }
        videoSliders["detail"]?.let { Ui.setSlider(it, (params.detail * 100).toInt()) }
        videoSliders["smooth"]?.let { Ui.setSlider(it, params.smoothLevel) }
    }

    private fun syncPhotoSliders() {
        photoSliders["strength"]?.let { Ui.setSlider(it, (photoParams.strength * 100).toInt()) }
        photoSliders["far"]?.let { Ui.setSlider(it, (photoParams.farKeep * 100).toInt()) }
        photoSliders["detail"]?.let { Ui.setSlider(it, (photoParams.detail * 100).toInt()) }
    }

    /** 手动改过参数就不再声称是某个预设。 */
    private fun markVideoCustom() {
        currentMode = "custom"
        paintChips(modeChips, null)
    }

    private fun markPhotoCustom() {
        currentPhotoMode = "custom"
        paintChips(modeChips, null)
    }

    private fun applyMode(mode: String) {
        currentMode = mode
        params = Processor.MODES[mode] ?: BlendParams()
        viewMode = "processed"
        paintChips(modeChips, mode)
        syncVideoSliders()
        refreshPreview()
    }

    private fun applyPhotoMode(mode: String) {
        currentPhotoMode = mode
        photoParams = Processor.MODES[mode] ?: BlendParams()
        photoView = "processed"
        paintChips(modeChips, mode)
        syncPhotoSliders()
        render()
    }

    // ------------------------------------------------------------ 导出

    /** 把即将用于这次导出的参数写成人能读的一行，便于核对“看到的=导出用的”。 */
    private fun paramSummary(): String {
        val p = params
        val s = (p.strength * 100).toInt()
        return if (videoEngine == "dcp") {
            "参数：纯物理 ARP-DCP · 强度 $s · 暗部提亮 ${(videoLift * 100).toInt()}"
        } else {
            val smooth = listOf("关", "弱", "中", "强")[p.smoothLevel.coerceIn(0, 3)]
            "参数：物理-神经融合 · 强度 $s · 远景 ${(p.farKeep * 100).toInt()} · " +
                "回填 ${(p.detail * 100).toInt()} · 稳定 $smooth"
        }
    }

    private fun startExport() {
        if (busy || processJob?.isActive == true) { toast("当前任务仍在进行"); return }
        if (store.count <= 0) { toast("请先完成处理"); return }
        // 导出用一份参数快照，后续再动滑杆也不影响这一次的结果
        val paramSnap = params.copy()
        val sideBySide = exportSideBySide
        val audio = keepAudio
        val srcUri = videoUri
        val maxLong = exportMaxLong
        val engine = videoEngine
        val lift = videoLift
        val night = videoScene?.kind == SceneDetect.Kind.NIGHT
        android.util.Log.i("wujing", "export params: engine=$engine " +
            "strength=${paramSnap.strength} far=${paramSnap.farKeep} " +
            "detail=${paramSnap.detail} smooth=${paramSnap.smoothLevel}")
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outDir = File(getExternalFilesDir(null) ?: cacheDir, "exports").apply { mkdirs() }
        val out = File(outDir, "wujing_$stamp.mp4")
        busy = true
        progress = 0
        statusText = "正在合成与编码…"
        syncProgress()
        val startUs = store.timesUs.firstOrNull() ?: (startDs * 100_000L)
        val endUs = (store.timesUs.lastOrNull() ?: (endDs * 100_000L)) + 1_000L
        exportJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            try {
                withContext(Dispatchers.Default) {
                    val taskContext = coroutineContext
                    val renderer = Processor.FrameRenderer(store, paramSnap, maxLong)
                    val provider: (Int) -> Bitmap = { i ->
                        if (engine == "dcp") {
                            val d = processor.dcpOne(store, i, paramSnap, lift, night)
                            if (sideBySide) {
                                val o = store.loadFull(i)
                                val outBmp = if (o != null) splitComposeAligned(o, d, 0.5f) else d
                                if (outBmp !== d) d.recycle()
                                o?.recycle()
                                outBmp
                            } else d
                        } else if (sideBySide) {
                            processor.sideBySideOne(store, i, paramSnap, maxLong)
                        } else {
                            renderer.render(i)
                        }
                    }
                    VideoExporter(applicationContext).export(
                        store.count, store.fps, out, srcUri, startUs, endUs, audio,
                        if (sideBySide) 16_000_000 else 10_000_000,
                        provider,
                        checkActive = { taskContext.ensureActive() }
                    ) { p ->
                        val pct = (p * 100).toInt()
                        runOnUiThread {
                            if (exportJob === myJob && !isFinishing && !isDestroyed) {
                                progress = pct
                                statusText = "合成与编码 ${pct}%"
                                syncProgress()
                            }
                        }
                    }
                }
                if (exportJob !== myJob || isFinishing || isDestroyed) return@launch
                lastExport = out
                busy = false
                statusText = "导出完成：${out.name}（${Ui.fmtSize(out.length())}）"
                render()
            } catch (e: CancellationException) {
                runCatching { out.delete() }
                throw e
            } catch (e: Throwable) {
                if (exportJob === myJob && !isFinishing && !isDestroyed) {
                    val msg = if (e is OutOfMemoryError) "内存不足，请尝试降低导出分辨率" else e.message
                    statusText = "导出失败：$msg"
                    syncProgress()
                }
            } finally {
                if (exportJob === myJob) {
                    busy = false
                    exportJob = null
                }
            }
        }
    }

    private fun syncProgress() {
        progressBar?.let {
            it.progress = progress
            it.visibility = if (busy) View.VISIBLE else View.GONE
        }
        // 状态为空时保留页面上的默认提示，不要覆盖成空白
        statusView?.let { if (statusText.isNotEmpty()) it.text = statusText }
    }

    private fun playExport(f: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }.onFailure { toast("无法播放：${it.message}") }
    }

    private fun shareExport(f: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "分享成片"))
        }.onFailure { toast("分享失败：${it.message}") }
    }

    private fun saveToGallery(f: File) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast("系统版本较低，请用「分享」保存到相册")
            return
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, f.name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/雾镜")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("无法创建媒体条目")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            f.inputStream().use { it.copyTo(out) }
                        } ?: throw IllegalStateException("无法写入相册")
                        values.clear()
                        values.put(MediaStore.Video.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    } catch (t: Throwable) {
                        runCatching { resolver.delete(uri, null, null) }
                        throw t
                    }
                }
                toast("已保存到相册 Movies/雾镜")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val msg = if (e is OutOfMemoryError) "图片过大，内存不足" else e.message
                toast("保存失败：$msg")
            }
        }
    }

    // ------------------------------------------------------------ 杂项

    /** 本次处理的实测数据：设备、推理尺寸、实跑帧数与总耗时。 */
    private fun perfLine(): String {
        if (store.count <= 0) return ""
        val total = store.elapsedMs / 1000
        val totalTxt = if (total >= 60)
            String.format(Locale.US, "%.1f 分钟", total / 60.0) else "$total 秒"
        val reuse = store.count - store.inferred
        val reuseTxt = if (reuse > 0) "（另 $reuse 帧复用）" else ""
        return "${Build.MODEL} · 推理 ${store.feedW}×${store.feedH} · " +
            "${store.inferred} 帧实跑模型$reuseTxt · 共 $totalTxt"
    }

    /** 把旧版放在 cacheDir 的缓存搬到 filesDir，避免升级后丢工作区。 */
    private fun migrateCache(old: File, target: File) {
        try {
            if (!old.exists() || target.exists()) return
            target.parentFile?.mkdirs()
            if (!old.renameTo(target)) {
                old.copyRecursively(target, overwrite = true)
                old.deleteRecursively()
            }
        } catch (_: Throwable) {
            // 迁移失败不影响使用，重新处理即可
        }
    }

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    }.getOrDefault("")

    private fun runBenchmark() {
        if (busy) { toast("正在处理，请稍后再试"); return }
        busy = true
        toast("测试中，约需 30 秒")
        benchmarkJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            try {
                val rows = withContext(Dispatchers.Default) {
                    val taskContext = coroutineContext
                    Benchmark.report(applicationContext) { taskContext.ensureActive() }
                }
                if (benchmarkJob !== myJob) return@launch
                busy = false
                if (!isFinishing && !isDestroyed) {
                    val msg = rows.joinToString("\n") { r ->
                        if (r.ok) "${r.width}×${r.height}  ${r.backend}：${r.msPerFrame} ms/帧"
                        else "${r.width}×${r.height}  ${r.backend}：失败（${r.note}）"
                    }
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("单帧推理耗时")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (benchmarkJob === myJob && !isFinishing && !isDestroyed) toast("测试失败：${e.message}")
            } finally {
                if (benchmarkJob === myJob) {
                    busy = false
                    benchmarkJob = null
                }
            }
        }
    }


    // ------------------------------------------------------------ 照片去雾

    private fun photoContent(): View {
        val col = page()
        val session = photoSession

        if (session == null && photoPreviewBitmap != null) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = Ui.rounded(Ui.PREVIEW_BG, 16f, this@MainActivity)
                clipToOutline = true
                setImageBitmap(photoPreviewBitmap)
            }
            ivPreview = iv
            val bmp = photoPreviewBitmap!!
            val aspect = bmp.width.toFloat() / bmp.height
            val availW = resources.displayMetrics.widthPixels - Ui.dp(this, 32)
            val h = (availW / aspect).toInt().coerceIn(Ui.dp(this, 160), Ui.dp(this, 420))
            col.addView(iv, LinearLayout.LayoutParams(-1, h))
            col.addView(Ui.caption(this, "已选择 ${bmp.width}×${bmp.height} · 正在分析…").apply {
                setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
            })
            col.addView(Ui.spacer(this, 12))
            col.addView(Ui.card(this).apply {
                addView(Ui.body(this@MainActivity, "首次分析需要跑一次模型，约 2–15 秒（取决于推理分辨率）。").apply {
                    setPadding(0, 0, 0, 0)
                })
            })
            return col
        }

        if (session == null) {
            col.addView(Ui.card(this).apply {
                addView(TextView(this@MainActivity).apply {
                    text = "还没有选择照片"
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(Ui.TEXT)
                })
                addView(Ui.body(this@MainActivity, "照片与视频走同一条去雾链路，单张照片只推理一次，调参即时生效。").apply {
                    setPadding(0, Ui.dp(this@MainActivity, 6), 0, Ui.dp(this@MainActivity, 12))
                })
                addView(Ui.action(this@MainActivity, "从相册选择照片", true) {
                    pickImageFromGallery()
                })
            })
            return col
        }

        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = Ui.rounded(Ui.PREVIEW_BG, 16f, this@MainActivity, Ui.LINE)
            clipToOutline = true
        }
        ivPreview = iv
        if (batchQueue.size > 1) {
            col.addView(Ui.card(this, 12).apply {
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(Ui.body(
                        this@MainActivity,
                        "批量定调模式（共 ${batchQueue.size} 张）：先用第 1 张调好引擎与滑杆，再点底部「批量对比」或「批量成片」。"
                    ).apply { setTextColor(Ui.TEXT) }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(Ui.mini(this@MainActivity, "退出批量") {
                        if (batchRunning || batchJob?.isActive == true) {
                            toast("批量处理进行中，请点「取消」中止")
                            return@mini
                        }
                        batchQueue = emptyList()
                        render()
                    })
                })
                if (batchRunning || batchJob?.isActive == true || statusText.startsWith("批量")) {
                    val pb = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = this@MainActivity.progress
                        visibility = if (batchRunning || batchJob?.isActive == true) View.VISIBLE else View.GONE
                        progressTintList = android.content.res.ColorStateList.valueOf(Ui.BRAND)
                        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1F2F3D.toInt())
                    }
                    progressBar = pb
                    addView(pb, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8) })
                    val st = Ui.caption(this@MainActivity, statusText).apply {
                        setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
                    }
                    statusView = st
                    addView(st)
                }
            })
            col.addView(Ui.spacer(this, 12))
        }
        val aspect = session.width.toFloat() / session.height
        val availW = resources.displayMetrics.widthPixels - Ui.dp(this, 32)
        val h = (availW / aspect).toInt().coerceIn(Ui.dp(this, 160), Ui.dp(this, 420))
        col.addView(iv, LinearLayout.LayoutParams(-1, h))
        previewBitmap?.let { if (!it.isRecycled) iv.setImageBitmap(it) }
        attachPreviewGestures(iv, isPhoto = true)
        val gestureHint = if (photoView == "split") "左右滑动画面拖移分割线" else "按住画面对比原片"
        col.addView(Ui.caption(this, "${session.width}×${session.height} · $gestureHint").apply {
            setPadding(0, Ui.dp(this@MainActivity, 6), 0, 0)
        })
        session.fusionStats?.let { st ->
            col.addView(Ui.spacer(this, 8))
            val timingLine = "端侧耗时 ${"%.2f".format(session.totalMs / 1000f)}s" +
                "（MCT ${session.mctMs}ms · ARP ${session.arpMs}ms · 深度 ${session.depthMs}ms）"
            val effTakeover = (st.dayFactor * st.physGate * 0.85f).coerceIn(0f, 1f)
            val gateLine = when {
                st.dayFactor <= 0f ->
                    "物理门控：夜景暗光保护（暗部 ${"%.0f".format(st.darkRatio * 100)}% · 亮度 ${st.meanLum255.toInt()}）· 100% 纯神经基底"
                st.dayFactor < 0.85f && effTakeover < 0.05f ->
                    "物理门控：暮色暗部保护（抑制 ${"%.0f".format((1f - st.dayFactor) * 100)}%）· 柔和神经基底"
                effTakeover >= 0.05f && st.oodExposureGate >= st.residualRescueGate ->
                    "物理门控：分布外高光防过暗 · ARP-DCP 最大接管 ${"%.0f".format(effTakeover * 100)}%（sky=${"%.2f".format(st.skyMean)}）"
                effTakeover >= 0.05f ->
                    "物理门控：残余雾物理兜底 · ARP-DCP 最大接管 ${"%.0f".format(effTakeover * 100)}%（dcM=${"%.2f".format(st.dcMct)} → dcA=${"%.2f".format(st.dcArp)}）"
                else ->
                    "物理门控：常规实拍零污染 · MCT 基底 + 受保护高频边缘（dcM=${"%.2f".format(st.dcMct)} / dcA=${"%.2f".format(st.dcArp)}）"
            }
            col.addView(Ui.card(this, 10).apply {
                addView(Ui.caption(this@MainActivity, timingLine))
                addView(Ui.caption(this@MainActivity, gateLine).apply {
                    setTextColor(if (effTakeover >= 0.05f) Ui.BRAND else Ui.MUTED)
                    setPadding(0, Ui.dp(this@MainActivity, 2), 0, 0)
                })
            })
        }

        col.addView(Ui.spacer(this, 12))
        val modeIndex = when (photoView) {
            "original" -> 0
            "weights" -> 2
            "processed" -> 1
            else -> -1
        }
        col.addView(Ui.segment(this, listOf("原片", "处理后", "分区强度"), modeIndex) { idx ->
            photoView = when (idx) {
                0 -> "original"
                2 -> "weights"
                else -> "processed"
            }
            render()
        })
        col.addView(Ui.spacer(this, 8))
        col.addView(Ui.row(
            this, 8,
            Ui.chip(this, "分屏对比", photoView == "split") { photoView = "split"; render() },
            Ui.chip(this, "原片", photoView == "original") { photoView = "original"; render() }
        ))
        if (photoView == "split") {
            col.addView(Ui.spacer(this, 4))
            col.addView(Ui.sliderRow(this, "分割线位置（左侧原片）", 100,
                (splitRatio * 100).toInt(), { "$it%" }) { v ->
                splitRatio = (v / 100f).coerceIn(0.05f, 0.95f)
                refreshPhoto()
            })
        } else if (photoView == "weights") {
            col.addView(Ui.caption(this, "偏蓝=保留原片雾感，偏橙=去雾力度大。"))
        }

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "去雾引擎"))
        col.addView(Ui.spacer(this, 10))
        val pIdx = when (photoEngine) {
            "model" -> 1
            "dcp" -> 2
            else -> 0
        }
        col.addView(Ui.segment(this, listOf("物理融合", "纯神经 MCT", "纯物理 ARP-DCP"), pIdx) { i ->
            photoAuto = (i == 0)
            photoEngine = when (i) {
                1 -> "model"
                2 -> "dcp"
                else -> "hybrid"
            }
            if (photoEngine == "dcp" && photoView == "weights") photoView = "processed"
            render()
        })
        col.addView(Ui.spacer(this, 6))
        col.addView(Ui.caption(this, photoEngineNote()))

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "推理分辨率"))
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.segment(this, listOf("快速", "标准", "精细"), photoRes) { i ->
            if (i != photoRes) {
                if (busy || photoBusy || photoLoading) {
                    toast("当前任务仍在进行，请稍候")
                    render()
                    return@segment
                }
                val prevRes = photoRes
                photoRes = i
                analyzeCurrentPhoto(prevRes)
            }
        })
        col.addView(Ui.spacer(this, 6))
        col.addView(Ui.caption(this, photoResHint() + "。三档均为全分辨率曲线映射，档位越高输出像素越精细。"))

        col.addView(Ui.spacer(this, 18))
        col.addView(Ui.section(this, "创作模式"))
        col.addView(Ui.spacer(this, 10))
        val chips = listOf("clear", "natural", "misty").map { key ->
            Ui.chip(this, Processor.MODE_LABELS[key] ?: key, currentPhotoMode == key) {
                applyPhotoMode(key)
            }
        }
        modeChips = chips
        col.addView(Ui.row(this, 8, *chips.toTypedArray()))

        col.addView(Ui.spacer(this, 18))
        photoSliders = mutableMapOf()
        col.addView(Ui.card(this).apply {
            addView(Ui.sliderRow(this@MainActivity, "整体清晰度", 100, (photoParams.strength * 100).toInt(),
                { "$it" }) { v ->
                photoParams = photoParams.copy(strength = v / 100f); markPhotoCustom(); refreshPhoto()
            }.also { photoSliders["strength"] = it })
            // 暗通道逐像素求解，不经过深度分区与模型输出，这两项对它无效，隐藏以免误导
            if (photoEngine != "dcp") {
                addView(Ui.sliderRow(this@MainActivity, "远景雾感保留", 100, (photoParams.farKeep * 100).toInt(),
                    { "$it" }) { v ->
                    photoParams = photoParams.copy(farKeep = v / 100f); markPhotoCustom(); refreshPhoto()
                }.also { photoSliders["far"] = it })
                addView(Ui.sliderRow(this@MainActivity, "细节回填", 100, (photoParams.detail * 100).toInt(),
                    { "$it" }) { v ->
                    photoParams = photoParams.copy(detail = v / 100f); markPhotoCustom(); refreshPhoto()
                }.also { photoSliders["detail"] = it })
            }
        })
        if (photoEngine == "dcp") {
            col.addView(Ui.sliderRow(this, "暗部提亮", 100, (photoLift * 100).toInt(),
                { "$it" }) { v ->
                photoLift = v / 100f
                refreshPhoto()
            })
        }
        col.addView(Ui.spacer(this, 10))
        col.addView(Ui.caption(this, "照片没有跨帧问题，稳定档位对单张图不起作用。"))
        return col
    }

    private fun photoBottomBar(): View = Ui.bottomBarContainer(this).apply {
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 10),
                Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 16))
            if (batchQueue.size > 1) {
                addView(Ui.action(this@MainActivity, "取消", false) {
                    if (batchJob?.isActive == true) {
                        batchJob?.cancel()
                    } else {
                        batchQueue = emptyList()
                        render()
                    }
                }, LinearLayout.LayoutParams(0, -2, 0.9f))
                addView(View(this@MainActivity), LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 8), 1))
                addView(Ui.action(
                    this@MainActivity,
                    "批量对比",
                    false,
                    photoSession != null && !photoLoading && !photoBusy && !batchRunning && batchJob?.isActive != true
                ) {
                    startBatchPhotos(batchQueue, asComparison = true)
                }, LinearLayout.LayoutParams(0, -2, 1.2f))
                addView(View(this@MainActivity), LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 8), 1))
                addView(Ui.action(
                    this@MainActivity,
                    "批量成片 (${batchQueue.size})",
                    true,
                    photoSession != null && !photoLoading && !photoBusy && !batchRunning && batchJob?.isActive != true
                ) {
                    startBatchPhotos(batchQueue, asComparison = false)
                }, LinearLayout.LayoutParams(0, -2, 1.3f))
                return@apply
            }
            addView(Ui.action(this@MainActivity, "换一张", false) {
                pickImageFromGallery()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 10), 1))
            addView(Ui.action(this@MainActivity, "存相册", true, photoSession != null && !photoLoading && !photoBusy && !batchRunning) {
            if (busy || photoBusy || photoLoading || batchRunning) { toast("正在处理，请稍候"); return@action }
            val session = photoSession
            if (session != null) {
                val engine = photoEngine
                val p = photoParams.copy()
                val lift = photoLift
                val night = photoScene?.kind == SceneDetect.Kind.NIGHT
                photoBusy = true
                photoSaveJob = lifecycleScope.launch {
                    val myJob = coroutineContext[Job]
                    try {
                        toast("正在生成…")
                        val bmp = withContext(Dispatchers.Default) {
                            if (engine == "dcp") Dcp.dehaze(session.full, p.strength, lift, 0.95f, night)
                            else session.processed(p, pureNeural = (engine == "model"))
                        }
                        savePhotoToGallery(bmp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (photoSaveJob === myJob && !isFinishing && !isDestroyed) {
                            val msg = if (e is OutOfMemoryError) "图片过大，内存不足" else e.message
                            toast("生成失败：$msg")
                        }
                    } finally {
                        if (photoSaveJob === myJob) {
                            photoBusy = false
                            photoSaveJob = null
                        }
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1.2f))
        addView(View(this@MainActivity), LinearLayout.LayoutParams(Ui.dp(this@MainActivity, 10), 1))
        addView(Ui.action(this@MainActivity, "对比图", false, photoSession != null && !photoLoading && !photoBusy && !batchRunning) {
            if (busy || photoBusy || photoLoading || batchRunning) { toast("正在处理，请稍候"); return@action }
            val session = photoSession
            if (session != null) {
                val engine = photoEngine
                val p = photoParams.copy()
                val lift = photoLift
                val night = photoScene?.kind == SceneDetect.Kind.NIGHT
                photoBusy = true
                photoSaveJob = lifecycleScope.launch {
                    val myJob = coroutineContext[Job]
                    try {
                        toast("正在生成…")
                        val bmp = withContext(Dispatchers.Default) {
                            if (engine == "dcp") {
                                val d = Dcp.dehaze(session.full, p.strength, lift, 0.95f, night)
                                try {
                                    splitComposeAligned(session.full, d, 0.5f)
                                } finally {
                                    if (!d.isRecycled) d.recycle()
                                }
                            } else {
                                session.sideBySide(p, pureNeural = (engine == "model"))
                            }
                        }
                        savePhotoToGallery(bmp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (photoSaveJob === myJob && !isFinishing && !isDestroyed) {
                            val msg = if (e is OutOfMemoryError) "图片过大，内存不足" else e.message
                            toast("生成失败：$msg")
                        }
                    } finally {
                        if (photoSaveJob === myJob) {
                            photoBusy = false
                            photoSaveJob = null
                        }
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1.2f))
        })
    }

    /** 照片深度估计像素预算。 */
    private fun photoBudget(): Int = when (photoRes) {
        0 -> 416 * 288
        2 -> 1024 * 768
        else -> 640 * 480
    }

    /** 照片全分辨率解码长边上限：三档对应 1080 / 1600 / 2048px。 */
    private fun photoMaxLong(): Int = when (photoRes) {
        0 -> 1080
        2 -> 2048
        else -> 1600
    }

    private fun photoResHint(): String = when (photoRes) {
        0 -> "长边 1080px · 极速预览与批量定调"
        2 -> "长边 2048px · 超清全细节出片"
        else -> "长边 1600px · 兼顾速度与高清纹理"
    }

    private fun analyzeCurrentPhoto(prevRes: Int = photoRes) {
        val uri = photoUri
        if (uri == null) {
            photoLoading = false
            return
        }
        if (busy || photoBusy || batchRunning) {
            photoLoading = false
            return
        }
        val budget = photoBudget()
        val maxLong = photoMaxLong()
        photoBusy = true
        photoAnalyzeJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            try {
                val (session, sc) = withContext(Dispatchers.Default) {
                    val taskContext = coroutineContext
                    val s = processor.analyzePhoto(uri, budget, maxLong) { taskContext.ensureActive() }
                    try {
                        val detected = SceneDetect.analyze(s.full)
                        taskContext.ensureActive()
                        s to detected
                    } catch (t: Throwable) {
                        s.recycle()
                        throw t
                    }
                }
                if (photoAnalyzeJob !== myJob || isFinishing || isDestroyed) {
                    session.recycle()
                    return@launch
                }
                val prevRefresh = photoRefreshJob
                prevRefresh?.cancel()
                val old = photoSession
                photoSession = session
                photoLoading = false
                // 保留用户已选模式/巡检预设（detail=0.85f）或手动滑杆参数，仅在夜景自动模式下限幅强度。
                photoScene = sc
                applyPhotoScene()
                // 只解除引用，不回收：它可能正显示在 ImageView 上
                val oldPreview = previewBitmap
                previewBitmap = null
                photoBusy = false
                render()
                if (old !== session) releaseSessionWhenIdle(old, prevRefresh)
                if (oldPreview != null && oldPreview !== photoPreviewBitmap && oldPreview !== session.full && !oldPreview.isRecycled) {
                    oldPreview.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (photoAnalyzeJob === myJob) {
                    photoRes = prevRes
                    photoBusy = false
                    photoLoading = false
                    if (photoSession == null) {
                        val stalePreview = photoPreviewBitmap
                        photoPreviewBitmap = null
                        if (previewBitmap === stalePreview) previewBitmap = null
                        stalePreview?.let { if (!it.isRecycled) it.recycle() }
                    }
                    if (!isFinishing && !isDestroyed) {
                        val msg = if (e is OutOfMemoryError) "图片过大，内存不足" else e.message
                        toast("照片处理失败：$msg")
                        render()
                    }
                }
            } finally {
                if (photoAnalyzeJob === myJob) {
                    photoBusy = false
                    photoLoading = false
                    photoAnalyzeJob = null
                }
            }
        }
    }

    private fun onImagePicked(uri: Uri) {
        if (busy || batchRunning || batchJob?.isActive == true) {
            toast("当前任务仍在进行，请稍候")
            return
        }
        photoLoadJob?.cancel()
        photoAnalyzeJob?.cancel()
        val prevRefresh = photoRefreshJob
        prevRefresh?.cancel()
        val oldSession = photoSession
        photoSession = null
        photoScene = null
        val oldPreview = previewBitmap
        previewBitmap = null
        safeRecyclePreview(oldPreview)
        releaseSessionWhenIdle(oldSession, prevRefresh)

        photoUri = uri
        photoView = "processed"
        screen = Screen.PHOTO
        history.clear()
        history.addLast(Screen.HOME)
        photoLoading = true
        // 先把选中的图片缩小显示出来，别让用户对着空页面等模型
        photoLoadJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            val preview = withContext(Dispatchers.IO) {
                runCatching { decodePreview(uri) }.getOrNull()
            }
            if (photoLoadJob !== myJob || isFinishing || isDestroyed || screen != Screen.PHOTO) {
                preview?.let { if (!it.isRecycled) it.recycle() }
                return@launch
            }
            val oldPhotoPreview = photoPreviewBitmap
            photoPreviewBitmap = preview
            val prevBmp = previewBitmap
            previewBitmap = preview
            render()
            // render 之后旧预览已经不在界面上，这时回收才安全
            if (prevBmp != null && prevBmp !== preview && prevBmp !== oldPhotoPreview && !prevBmp.isRecycled) {
                prevBmp.recycle()
            }
            if (oldPhotoPreview != null && oldPhotoPreview !== preview && !oldPhotoPreview.isRecycled) {
                oldPhotoPreview.recycle()
            }
            photoLoadJob = null
            analyzeCurrentPhoto()
        }
    }

    /** 长边 1080 的快速预览解码（自动纠正 EXIF 方向）。 */
    private fun decodePreview(uri: Uri): Bitmap? {
        val cr = contentResolver
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while ((longSide + sample - 1) / sample > 1080) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = cr.openInputStream(uri)?.use {
            android.graphics.BitmapFactory.decodeStream(it, null, opts)
        } ?: return null
        return VideoFrames.applyExifOrientation(this, uri, bmp)
    }

    private fun refreshPhoto() {
        if (photoLoading || photoBusy) return
        val session = photoSession ?: return
        val iv = ivPreview ?: return
        val seq = ++photoRefreshSeq
        if (photoRefreshJob?.isActive == true) {
            photoRefreshDirty = true
            return
        }
        val view = photoView
        val p = photoParams.copy()
        val ratio = splitRatio
        val engine = photoEngine
        val lift = photoLift
        val night = photoScene?.kind == SceneDetect.Kind.NIGHT
        photoRefreshDirty = false
        photoRefreshJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            try {
                val bmp = withContext(Dispatchers.Default) {
                    if (engine == "dcp") {
                        when (view) {
                            "original" -> session.full
                            "split" -> {
                                val d = Dcp.dehaze(session.full, p.strength, lift, 0.95f, night)
                                try {
                                    splitComposeAligned(session.full, d, ratio)
                                } finally {
                                    if (!d.isRecycled) d.recycle()
                                }
                            }
                            else -> Dcp.dehaze(session.full, p.strength, lift, 0.95f, night)
                        }
                    } else {
                        val pureNeural = (engine == "model")
                        when (view) {
                            "original" -> session.full
                            "weights" -> session.weightsOverlay(p)
                            "split" -> session.split(p, ratio, pureNeural)
                            else -> session.processed(p, pureNeural)
                        }
                    }
                }
                if (photoRefreshJob === myJob && ivPreview === iv && seq == photoRefreshSeq && !session.full.isRecycled) {
                    val old = previewBitmap
                    previewBitmap = bmp
                    iv.setImageBitmap(bmp)
                    if (old !== bmp) safeRecyclePreview(old)
                    if (photoPreviewBitmap != null && photoPreviewBitmap !== bmp && !photoPreviewBitmap!!.isRecycled) {
                        photoPreviewBitmap!!.recycle()
                        photoPreviewBitmap = null
                    }
                } else {
                    if (bmp !== session.full && bmp !== photoPreviewBitmap && !bmp.isRecycled) {
                        bmp.recycle()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 单次刷新失败（含内存不足）不应让应用崩溃，保留上一张
                if (e is OutOfMemoryError && !isFinishing && !isDestroyed) {
                    toast("图片过大，内存不足，已保留上一张")
                }
            } finally {
                if (photoRefreshJob === myJob) {
                    photoRefreshJob = null
                    if (photoRefreshDirty && !isFinishing && !isDestroyed && !photoBusy && !photoLoading) {
                        photoRefreshDirty = false
                        refreshPhoto()
                    }
                }
            }
        }
    }

    private suspend fun savePhotoToGallery(bmp: Bitmap) {
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                val outFile = withContext(Dispatchers.IO) {
                    File(cacheDir, "wujing_photo_$stamp.jpg").also { file ->
                        file.outputStream().use { out ->
                            check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "图片编码失败" }
                        }
                    }
                }
                val shareUri = FileProvider.getUriForFile(
                    this@MainActivity, "$packageName.fileprovider", outFile
                )
                if (!isFinishing && !isDestroyed) {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, shareUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "保存或分享照片"))
                }
                return
            }
            withContext(Dispatchers.IO) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "wujing_$stamp.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/雾镜")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("无法创建媒体条目")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "图片编码失败" }
                    } ?: throw IllegalStateException("无法写入相册")
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
            }
            if (!isFinishing && !isDestroyed) toast("已保存到相册 Pictures/雾镜")
        } finally {
            if (bmp !== photoSession?.full && bmp !== photoPreviewBitmap && !bmp.isRecycled) {
                bmp.recycle()
            }
        }
    }


    // ------------------------------------------------------------ 场景识别与自动路由

    /** 按识别结果决定视频引擎与夜景高光保护。只在自动模式下生效。 */
    private fun applyVideoScene() {
        val sc = videoScene ?: return
        if (!videoAuto) return
        videoEngine = "hybrid"
        if (sc.kind == SceneDetect.Kind.NIGHT && currentMode == "clear") {
            params = params.copy(strength = minOf(params.strength, 0.75f))
        }
    }

    /** 按识别结果决定照片引擎与夜景高光保护。只在自动模式下生效。 */
    private fun applyPhotoScene() {
        val sc = photoScene ?: return
        if (!photoAuto) return
        photoEngine = "hybrid"
        if (sc.kind == SceneDetect.Kind.NIGHT && currentPhotoMode == "clear") {
            photoParams = photoParams.copy(strength = minOf(photoParams.strength, 0.75f))
        }
    }

    private fun videoEngineNote(): String {
        val sc = videoScene
        if (videoEngine == "dcp") {
            return "纯物理 ARP-DCP：全分辨率求解，适合白天浓雾、强天空与建筑细节。"
        }
        val base = "物理-神经融合：MCT 基底 + 自研 ARP-DCP 物理先验引导强化前景并保护天空/暗部。"
        return if (sc != null) "$base（${sc.kind.label}）" else base
    }

    private fun photoEngineNote(): String {
        val sc = photoScene
        return when (photoEngine) {
            "dcp" -> "纯物理 ARP-DCP：全分辨率求解，适合白天浓雾、强天空与建筑细节。"
            "model" -> "纯神经 MCT：全分辨率曲线映射，色彩自然柔和（可与融合版直观对比）。"
            else -> {
                val base = "物理-神经融合：MCT 基底 + 自研 ARP-DCP 物理先验引导，白天去雾更透、夜景自动保护暗部。"
                if (sc != null) "$base（${sc.kind.label}）" else base
            }
        }
    }


    /** 抽样若干帧做场景识别，取多数判断，避免单帧刚好有车灯就误判成夜景。 */
    private fun detectVideoScene(store: FrameStore = this.store): SceneDetect.Result? {
        if (store.count <= 0) return null
        val n = minOf(5, store.count)
        var night = 0
        var actual = 0
        var dark = 0f
        var mean = 0f
        for (k in 0 until n) {
            val idx = (store.count - 1) * k / maxOf(1, n - 1)
            val bmp = store.loadFull(idx) ?: continue
            val r = try {
                SceneDetect.analyze(bmp)
            } finally {
                bmp.recycle()
            }
            actual++
            if (r.kind == SceneDetect.Kind.NIGHT) night++
            dark += r.darkRatio
            mean += r.mean
        }
        if (actual == 0) return null
        val isNight = night * 2 >= actual
        return SceneDetect.Result(
            if (isNight) SceneDetect.Kind.NIGHT else SceneDetect.Kind.DAY,
            dark / actual, mean / actual,
            "抽检 $actual 帧，$night 帧偏暗（暗部 ${(dark / actual * 100).toInt()}%、" +
                "亮度 ${(mean / actual).toInt()}）。" +
                if (isNight) "已自动限制高光强度，采用深度模型柔和去雾。"
                else "按远近分区去雾。"
        )
    }

    private fun confirmClear() {
        if (busy || processJob?.isActive == true) { toast("当前任务仍在进行"); return }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("清理处理缓存")
            .setMessage("将删除 ${store.count} 帧的处理结果，原视频不受影响。下次需要重新处理。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清理") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { store.clear() }
                    if (isFinishing || isDestroyed) return@launch
                    ivPreview?.setImageDrawable(null)
                    safeRecyclePreview(previewBitmap)
                    previewBitmap = null
                    history.clear()
                    screen = Screen.HOME
                    render()
                    toast("缓存已清理")
                }
            }
            .show()
    }

    private fun toast(msg: String) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * 预览图手势交互：
     * - 分屏模式：左右滑动直接拖移分割线（拦截 ScrollView 滚动冲突）；
     * - 非分屏模式：按住立即显示原片，松手立即恢复处理后画面。
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachPreviewGestures(iv: ImageView, isPhoto: Boolean) {
        var tempOrig: Bitmap? = null
        iv.setOnTouchListener { v, ev ->
            val inSplit = if (isPhoto) photoView == "split" else viewMode == "split"
            if (inSplit) {
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        if (v.width > 0) {
                            splitRatio = (ev.x / v.width.toFloat()).coerceIn(0.05f, 0.95f)
                            if (isPhoto) refreshPhoto() else refreshPreview()
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> false
                }
            } else {
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        if (isPhoto) {
                            val orig = photoSession?.full
                            if (orig != null && !orig.isRecycled) iv.setImageBitmap(orig)
                        } else if (store.count > 0) {
                            val idx = previewIndex.coerceIn(0, store.count - 1)
                            val orig = runCatching { processor.originalOne(store, idx) }.getOrNull()
                            if (orig != null && !orig.isRecycled) {
                                tempOrig?.let { if (!it.isRecycled) it.recycle() }
                                tempOrig = orig
                                iv.setImageBitmap(orig)
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        val cur = previewBitmap
                        if (cur != null && !cur.isRecycled) iv.setImageBitmap(cur)
                        tempOrig?.let { if (!it.isRecycled) it.recycle() }
                        tempOrig = null
                        true
                    }
                    else -> false
                }
            }
        }
    }

    /** 批量离线照片去雾（沿用用户在第 1 张图上调好的参数、引擎与分辨率，支持成片或并排对比图导出，按返回键可随时中止）。 */
    private fun startBatchPhotos(uris: List<Uri>, asComparison: Boolean = false) {
        if (busy || photoBusy || photoLoading || batchRunning || batchJob?.isActive == true) {
            toast("当前任务仍在进行")
            return
        }
        val batchParams = photoParams.copy()
        val engine = photoEngine
        val lift = photoLift
        val budget = photoBudget()
        val maxLong = photoMaxLong()
        val firstSession = photoSession
        val firstNight = photoScene?.kind == SceneDetect.Kind.NIGHT
        busy = true
        batchRunning = true
        progress = 0
        statusText = "批量准备中（共 ${uris.size} 张）…"
        render()
        batchJob = lifecycleScope.launch {
            val myJob = coroutineContext[Job]
            var okCount = 0
            try {
                for ((i, uri) in uris.withIndex()) {
                    coroutineContext.ensureActive()
                    progress = (i * 100 / uris.size)
                    statusText = "批量处理 ${i + 1} / ${uris.size}…"
                    syncProgress()
                    withContext(Dispatchers.Default) {
                        val taskContext = coroutineContext
                        val reuseFirst = (i == 0 && firstSession != null && !firstSession.full.isRecycled)
                        if (!reuseFirst && engine == "dcp") {
                            val raw = processor.decodePhoto(uri, maxLong)
                            try {
                                taskContext.ensureActive()
                                val night = SceneDetect.analyze(raw).kind == SceneDetect.Kind.NIGHT
                                val d = Dcp.dehaze(raw, batchParams.strength, lift, 0.95f, night)
                                val bmp = if (asComparison) {
                                    try {
                                        splitComposeAligned(raw, d, 0.5f)
                                    } finally {
                                        if (!d.isRecycled) d.recycle()
                                    }
                                } else d
                                try {
                                    savePhotoSync(bmp, i + 1)
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            } finally {
                                if (!raw.isRecycled) raw.recycle()
                            }
                        } else {
                            val session = if (reuseFirst) firstSession!!
                            else processor.analyzePhoto(uri, budget, maxLong) { taskContext.ensureActive() }
                            val night = if (reuseFirst) firstNight else (SceneDetect.analyze(session.full).kind == SceneDetect.Kind.NIGHT)
                            try {
                                taskContext.ensureActive()
                                val bmp = if (engine == "dcp") {
                                    val d = Dcp.dehaze(session.full, batchParams.strength, lift, 0.95f, night)
                                    if (asComparison) {
                                        try {
                                            splitComposeAligned(session.full, d, 0.5f)
                                        } finally {
                                            if (!d.isRecycled) d.recycle()
                                        }
                                    } else d
                                } else {
                                    if (asComparison) session.sideBySide(batchParams, pureNeural = (engine == "model"))
                                    else session.processed(batchParams, pureNeural = (engine == "model"))
                                }
                                try {
                                    savePhotoSync(bmp, i + 1)
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            } finally {
                                if (!reuseFirst) session.recycle()
                            }
                        }
                    }
                    okCount++
                }
                if (batchJob !== myJob || isFinishing || isDestroyed) return@launch
                progress = 100
                statusText = "批量完成：已保存 $okCount / ${uris.size} 张到相册 Pictures/雾镜"
                toast(statusText)
                batchQueue = emptyList()
                val prevRefresh = photoRefreshJob
                prevRefresh?.cancel()
                val oldSession = photoSession
                photoSession = null
                val oldPreview = previewBitmap
                previewBitmap = null
                safeRecyclePreview(oldPreview)
                releaseSessionWhenIdle(oldSession, prevRefresh)
                screen = Screen.HOME
                history.clear()
            } catch (e: CancellationException) {
                if (batchJob === myJob) statusText = "批量已中止（已保存 $okCount 张）"
                throw e
            } catch (e: Throwable) {
                if (batchJob === myJob && !isFinishing && !isDestroyed) {
                    val msg = if (e is OutOfMemoryError) "内存不足" else e.message
                    statusText = "批量处理中断（已保存 $okCount 张）：$msg"
                    toast(statusText)
                }
            } finally {
                if (batchJob === myJob) {
                    busy = false
                    batchRunning = false
                    batchJob = null
                    if (!isFinishing && !isDestroyed) render()
                }
            }
        }
    }

    private fun savePhotoSync(bmp: Bitmap, seq: Int) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val outDir = File(getExternalFilesDir(null) ?: cacheDir, "exports").apply { mkdirs() }
            File(outDir, "wujing_batch_${stamp}_$seq.jpg").outputStream().use { out ->
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "图片编码失败" }
            }
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "wujing_batch_${stamp}_$seq.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/雾镜")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法创建媒体条目")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                check(bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "图片编码失败" }
            } ?: throw IllegalStateException("无法写入相册")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }
}
