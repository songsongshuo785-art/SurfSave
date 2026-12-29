package com.myAllVideoBrowser.ui.main.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.repository.PlaybackPositionStore
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.databinding.FragmentPlayerBinding
import com.myAllVideoBrowser.ui.main.base.BaseFragment
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.AppUtil
import com.myAllVideoBrowser.util.DisplayNameFormatter
import com.myAllVideoBrowser.util.proxy_utils.OkHttpProxyClient
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class VideoPlayerFragment : BaseFragment() {

    companion object {
        const val VIDEO_URL = "video_url"
        const val VIDEO_HEADERS = "video_headers"
        const val VIDEO_NAME = "video_name"
        const val VIDEO_SOURCE = "video_source"
        const val VIDEO_MEDIA_KIND = "video_media_kind"
        const val VIDEO_FORMAT_ID = "video_format_id"
        const val VIDEO_FORMAT_HEIGHT = "video_format_height"
        const val VIDEO_PAGE_URL = "video_page_url"
        const val VIDEO_EXTRACTOR_INPUT_URL = "video_extractor_input_url"
        const val VIDEO_MANIFEST_ENTRY_URL = "video_manifest_entry_url"
        const val VIDEO_MANIFEST_ENTRY_HEADERS = "video_manifest_entry_headers"
        const val VIDEO_MEDIA_IDENTITY = "video_media_identity"
        const val VIDEO_DETECTED_BY_SUPER_X = "video_detected_by_super_x"
        const val VIDEO_EXTRACTED_AT = "video_extracted_at"

        /**
         * 业务层直播判定（`VideoInfo.isLive`）。
         * 是否记录/恢复进度只看它，不看 media3 的 `isCurrentMediaItemLive`。
         */
        const val VIDEO_IS_LIVE = "video_is_live"
        const val SOURCE_BROWSER = "browser"
        const val SOURCE_VIDEO_LIBRARY = "video_library"
        private const val SEEK_INCREMENT_MS = 10_000L
        private const val TOP_BAR_PADDING_DP = 4
        private const val MENU_TRACKS = 1
        private const val MENU_SPEED = 2
        private const val MENU_ASPECT = 3
        private const val MENU_PIP = 4
        private const val POSITION_SAVE_INTERVAL_MS = 10_000L
        private const val LONG_PRESS_SPEED = 2f
    }

    @Inject
    lateinit var viewModelFactory: ViewModelProvider.Factory

    @Inject
    lateinit var appUtil: AppUtil

    @Inject
    lateinit var okHttpClient: OkHttpProxyClient

    @Inject
    lateinit var videoRepository: VideoRepository

    @Inject
    lateinit var playbackPositionStore: PlaybackPositionStore

    private var activeSession: PlayerMediaSession? = null
    private val player get() = requireNotNull(activeSession).player
    private var presentation = PlayerPresentation()
    private lateinit var urlRefresh: PlayerUrlRefresh
    private var recoveryTimeout: Runnable? = null
    private val transitionTimeout = Runnable { maybeStartPostponedTransition() }
    private var closing = false
    private val isPipMode get() = presentation.inPip

    // 水平滑动 seek（快进/快退）状态：滑动期间暂停播放以渲染目标帧预览，松手恢复
    private var seeking = false
    private var seekStartPos = 0L
    private var wasPlayingBeforeSeek = false
    private enum class GestureMode {
        NONE,
        SEEK,
        BRIGHTNESS,
        VOLUME,
        LONG_PRESS_SPEED
    }
    private var gestureMode = GestureMode.NONE
    private var verticalStartValue = 0f
    private var longPressOriginalSpeed: Float? = null
    private var gestureFeedbackHideRunnable: Runnable? = null
    // 滑动 seek 预览气泡节流：避免每个 move 都 Glide 取帧造成请求堆积卡顿
    private var lastPreviewTargetMs = 0L
    private var lastPreviewWallMs = 0L
    private var playbackErrorDialogShown = false
    private var errorDialog: AlertDialog? = null
    private var touchGestureConsumed = false
    private var touchGestureTracking = false

    private fun createGestureDetector(session: PlayerMediaSession): GestureDetector {
        return GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
            private fun ready() = activeSession === session && binding != null && !closing && !isPipMode

            override fun onDown(e: MotionEvent): Boolean {
                return ready() && !isBottomControlsTouch(e.y)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                // 双击左半屏快退、右半屏快进（幅度同 seekBack/Forward 的 10s）
                if (!ready() || isBottomControlsTouch(e.y)) return false
                val width = dataBinding.videoView.width
                if (width > 0 && e.x < width / 2f) {
                    player.seekBack()
                    showGestureFeedback(
                        R.drawable.surf_player_rewind,
                        getString(R.string.player_gesture_rewind, SEEK_INCREMENT_MS / 1000L)
                    )
                } else {
                    player.seekForward()
                    showGestureFeedback(
                        R.drawable.surf_player_forward,
                        getString(R.string.player_gesture_forward, SEEK_INCREMENT_MS / 1000L)
                    )
                }
                dataBinding.videoView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                touchGestureConsumed = true
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!ready()) return false
                dataBinding.videoView.performClick()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (!ready() || isBottomControlsTouch(e.y) || longPressOriginalSpeed != null) return
                gestureMode = GestureMode.LONG_PRESS_SPEED
                longPressOriginalSpeed = player.playbackParameters.speed
                player.playbackParameters = player.playbackParameters.withSpeed(LONG_PRESS_SPEED)
                showGestureFeedback(
                    R.drawable.ic_speed_24px,
                    getString(R.string.player_gesture_speed, formatSpeed(LONG_PRESS_SPEED))
                )
                dataBinding.videoView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (e1 == null || !ready()) return false
                val view = dataBinding.videoView
                // 触摸落在底部进度条区域 → 不抢事件，交给 PlayerView 自带 TimeBar（避免双 seek 打架）
                if (gestureMode == GestureMode.NONE && isBottomControlsTouch(e1.y)) return false
                // 右滑(totalDx>0)快进、左滑快退；用总位移判断主方向（避免增量 distanceX 抖动）
                val totalDx = e2.x - e1.x
                val totalDy = e2.y - e1.y
                if (longPressOriginalSpeed != null || gestureMode == GestureMode.LONG_PRESS_SPEED) {
                    return true
                }

                // Once a gesture crosses the slop threshold, its mode is fixed
                // until ACTION_UP/ACTION_CANCEL. This prevents a diagonal or
                // shaky finger path from switching between seek and volume/brightness.
                when (gestureMode) {
                    GestureMode.BRIGHTNESS,
                    GestureMode.VOLUME -> {
                        updateVerticalAdjustment(totalDy)
                        return true
                    }

                    GestureMode.SEEK -> {
                        return updateSeek(totalDx)
                    }

                    GestureMode.NONE -> Unit
                    GestureMode.LONG_PRESS_SPEED -> return true
                }

                if (abs(totalDy) > abs(totalDx) * 1.25f) {
                    gestureMode = if (e1.x < view.width / 2f) {
                        GestureMode.BRIGHTNESS
                    } else {
                        GestureMode.VOLUME
                    }
                    verticalStartValue = when (gestureMode) {
                        GestureMode.BRIGHTNESS -> currentBrightness()
                        GestureMode.VOLUME -> currentVolumeFraction()
                        else -> 0f
                    }
                    updateVerticalAdjustment(totalDy)
                    return true
                }
                if (abs(totalDx) < abs(totalDy) * 1.5f) return false
                gestureMode = GestureMode.SEEK
                return updateSeek(totalDx)
            }
        })
    }

    private fun updateSeek(totalDx: Float): Boolean {
        val view = dataBinding.videoView
        val duration = player.duration.coerceAtLeast(0L)
        if (view.width <= 0 || duration <= 0L) return false
        val width = view.width
        // 首次进入滑动 seek：暂停播放 + 记录起点（之后基于起点算总位移，避免累加抖动）
        if (!seeking) {
            seeking = true
            seekStartPos = player.currentPosition
            wasPlayingBeforeSeek = player.playWhenReady
            player.playWhenReady = false
            if (!view.isControllerFullyVisible) view.showController()
        }
        // 滑满整屏最多 ±30 秒（不按视频总时长百分比，避免长视频一拉跳很远）
        val maxSeekMs = 30_000L
        val target = (seekStartPos + (totalDx / width.toFloat() * maxSeekMs.toFloat()).toLong())
            .coerceIn(0L, duration)
        player.seekTo(target)
        showSeekPreview(target)
        return true
    }

    private fun isBottomControlsTouch(y: Float): Boolean {
        if (binding == null) return false
        val view = dataBinding.videoView
        val controllerH = view.findViewById<View>(R.id.player_bottom_controls).height
        return view.isControllerFullyVisible && controllerH > 0 && y > view.height - controllerH
    }

    private fun updateVerticalAdjustment(totalDy: Float) {
        val view = dataBinding.videoView
        if (view.width <= 0 || view.height <= 0) return

        val value = (verticalStartValue - totalDy / view.height.toFloat()).coerceIn(0f, 1f)
        when (gestureMode) {
            GestureMode.BRIGHTNESS -> setBrightness(value)
            GestureMode.VOLUME -> setVolume(value)
            else -> return
        }
        val label = when (gestureMode) {
            GestureMode.BRIGHTNESS -> getString(
                R.string.player_gesture_brightness,
                (value * 100).roundToInt()
            )
            GestureMode.VOLUME -> getString(
                R.string.player_gesture_volume,
                (value * 100).roundToInt()
            )
            else -> return
        }
        showGestureFeedback(
            if (gestureMode == GestureMode.BRIGHTNESS) {
                R.drawable.ic_light_mode_24px
            } else {
                R.drawable.ic_volume_up_24px
            },
            label
        )
    }

    private fun currentBrightness(): Float {
        val windowBrightness = activity?.window?.attributes?.screenBrightness
            ?.takeIf { it >= 0f }
        if (windowBrightness != null) return windowBrightness

        val resolver = context?.contentResolver ?: return 0.5f
        val systemBrightness = runCatching {
            Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        return ((systemBrightness ?: 128) / 255f).coerceIn(0f, 1f)
    }

    private fun setBrightness(value: Float) {
        val window = activity?.window ?: return
        val attributes = window.attributes
        attributes.screenBrightness = value
        window.attributes = attributes
    }

    private fun audioManager(): AudioManager? =
        requireContext().getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun currentVolumeFraction(): Float {
        val manager = audioManager() ?: return 0f
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) manager.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat() else 0f
    }

    private fun setVolume(value: Float) {
        val manager = audioManager() ?: return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max > 0) {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt(), 0)
        }
    }

    private fun showGestureFeedback(iconRes: Int, text: String) {
        if (binding == null) return
        gestureFeedbackHideRunnable?.let(dataBinding.root::removeCallbacks)
        dataBinding.gestureFeedbackIcon.setImageResource(iconRes)
        dataBinding.gestureFeedbackText.text = text
        dataBinding.gestureFeedback.contentDescription = text
        dataBinding.gestureFeedback.visibility = View.VISIBLE
        dataBinding.gestureFeedback.animate().cancel()
        dataBinding.gestureFeedback.alpha = 1f
        dataBinding.gestureFeedback.scaleX = 0.92f
        dataBinding.gestureFeedback.scaleY = 0.92f
        dataBinding.gestureFeedback.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(resources.getInteger(R.integer.motion_micro_ms).toLong())
            .start()
        val feedback = dataBinding.gestureFeedback
        val hide = Runnable {
            feedback.animate()
                .alpha(0f)
                .setDuration(resources.getInteger(R.integer.motion_micro_ms).toLong())
                .withEndAction {
                    feedback.visibility = View.GONE
                    feedback.alpha = 1f
                }
                .start()
        }
        gestureFeedbackHideRunnable = hide
        dataBinding.root.postDelayed(hide, 850L)
    }

    private fun finishTouchGestures(showFeedback: Boolean = true) {
        if (seeking) {
            seeking = false
            player.playWhenReady = wasPlayingBeforeSeek
            hideSeekPreview()
        }
        val originalSpeed = longPressOriginalSpeed
        longPressOriginalSpeed = null
        if (originalSpeed != null) {
            player.playbackParameters = player.playbackParameters.withSpeed(originalSpeed)
            if (showFeedback) {
                showGestureFeedback(
                    R.drawable.ic_speed_24px,
                    getString(R.string.player_gesture_speed_restored, formatSpeed(originalSpeed))
                )
            }
        }
        gestureMode = GestureMode.NONE
    }

    private lateinit var videoPlayerViewModel: VideoPlayerViewModel
    private var binding: FragmentPlayerBinding? = null
    private val dataBinding get() = requireNotNull(binding)

    fun getPlayerOrNull(): ExoPlayer? = activeSession?.player?.takeIf { view != null }

    fun setPipMode(inPip: Boolean) {
        val engine = getPlayerOrNull() ?: return
        presentation.setPip(engine, inPip) { (activity as? VideoPlayerActivity)?.refreshPipActions() }
        dataBinding.topBar.visibility = if (inPip) View.GONE else View.VISIBLE
        dataBinding.loadingBar.visibility = if (!inPip && engine.playbackState == Player.STATE_BUFFERING) {
            View.VISIBLE
        } else View.GONE
        dataBinding.videoView.useController = !inPip
        if (!inPip) dataBinding.videoView.showController()
    }

    /** 滑动 seek 时显示预览气泡：目标时间始终刷新，缩略图按节流加载（仅本地视频，远程只显示时间）。 */
    private fun showSeekPreview(targetMs: Long) {
        if (binding == null) return
        dataBinding.seekPreviewContainer.visibility = View.VISIBLE
        dataBinding.tvSeekTime.text = formatSeekTime(targetMs)
        // 远程视频（http/m3u8/mpd）不抽帧，只显示目标时间：隐藏缩略图框避免空白/旧图
        if (videoPlayerViewModel.videoUrl.get().toString().startsWith("http")) {
            dataBinding.ivSeekPreview.visibility = View.GONE
            Glide.with(this).clear(dataBinding.ivSeekPreview)
            return
        }
        dataBinding.ivSeekPreview.visibility = View.VISIBLE
        val now = SystemClock.uptimeMillis()
        if (Math.abs(targetMs - lastPreviewTargetMs) < 500 && now - lastPreviewWallMs < 100) return
        lastPreviewTargetMs = targetMs
        lastPreviewWallMs = now
        Glide.with(this)
            .load(videoPlayerViewModel.videoUrl.get())
            .apply(RequestOptions().frame(targetMs * 1000L))
            .into(dataBinding.ivSeekPreview)
    }

    /** 松手后隐藏预览气泡并取消待执行的 Glide 请求，避免滑动中请求堆积卡顿。 */
    private fun hideSeekPreview() {
        if (binding == null) return
        dataBinding.seekPreviewContainer.visibility = View.GONE
        Glide.with(this).clear(dataBinding.ivSeekPreview)
    }

    private fun formatSeekTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return "%02d:%02d".format(totalSec / 60, totalSec % 60)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        videoPlayerViewModel =
            ViewModelProvider(this, viewModelFactory)[VideoPlayerViewModel::class.java]
        closing = false
        playbackErrorDialogShown = false
        sharedElementTransitionStarted = false
        presentation = PlayerPresentation()
        urlRefresh = PlayerUrlRefresh(videoRepository)
        val input = PlaybackInput.read(
            arguments, videoPlayerViewModel.videoUrl.get() ?: Uri.EMPTY,
            videoPlayerViewModel.videoHeaders.get().orEmpty()
        )
        videoPlayerViewModel.videoUrl.set(input.url)
        videoPlayerViewModel.videoHeaders.set(input.headers)
        arguments?.getString(VIDEO_NAME)?.let {
            // Humanized display title (extension/separator cleanup, fallback to raw)
            videoPlayerViewModel.videoName.set(DisplayNameFormatter.clean(it).ifBlank { it })
        }
        val session = PlayerMediaSession(
            requireContext(), okHttpClient, playbackPositionStore, input, SEEK_INCREMENT_MS
        )
        activeSession = session
        val gestureDetector = createGestureDetector(session)
        binding = FragmentPlayerBinding.inflate(inflater, container, false).apply {
            val currentBinding = this

            currentBinding.viewModel = videoPlayerViewModel
            currentBinding.btnBack.setOnClickListener(navigationIconClickListener)
            currentBinding.videoView.player = player
            PlayerChrome.bind(currentBinding, player) { isPipMode }
            // 共享元素过渡目标端 transitionName，与 VideoFragment.startVideo 源端 "surf_video_thumb" 一致
            currentBinding.videoView.transitionName = "surf_video_thumb"
            // 默认画面比例：FIT（完整显示，不裁切不变形）。全屏按钮不再绑定 ZOOM，
            // 用户如需裁切/填满，通过「更多」右侧的画面比例入口显式选择。
            currentBinding.videoView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT

            currentBinding.btnMore.setOnClickListener { showOverflowMenu() }

            // 双击/滑动 seek 由 gestureDetector 处理；已识别手势由这里消费，普通单击由 onSingleTapConfirmed 触发。
            // 松手（UP/CANCEL）时若处于滑动 seek，恢复播放状态。
            currentBinding.videoView.setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    touchGestureConsumed = false
                }
                val handled = gestureDetector.onTouchEvent(e)
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    touchGestureTracking = handled
                }
                if (handled && e.actionMasked != MotionEvent.ACTION_DOWN) {
                    touchGestureConsumed = true
                }
                if (e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) {
                    val consumed = touchGestureTracking || touchGestureConsumed || gestureMode != GestureMode.NONE
                    finishTouchGestures()
                    touchGestureConsumed = false
                    touchGestureTracking = false
                    return@setOnTouchListener consumed
                }
                touchGestureTracking || touchGestureConsumed || gestureMode != GestureMode.NONE
            }
            player.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (activeSession === session) presentation.firstFrame()
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (activeSession === session) session.positions.validateRestore()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (activeSession !== session) return
                    if (playbackState == Player.STATE_READY) {
                        maybeStartPostponedTransition()
                        session.positions.validateRestore()
                    } else if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                        if (playbackState == Player.STATE_ENDED) {
                            session.positions.persist(force = true, reason = PlaybackSaveReason.PLAYBACK_ENDED)
                        }
                        maybeStartPostponedTransition()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (activeSession !== session || closing) return
                    AppLogger.w(
                        "PLAYER_ERROR: code=${error.errorCodeName} " +
                            "http=${findHttpResponseCode(error) ?: "none"} " +
                            "mediaHost=${session.input.url.host ?: "unknown"}"
                    )
                    maybeStartPostponedTransition()
                    if (!tryRefreshExpiredRemoteUrl(session, error)) showPlaybackError(error)
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (activeSession === session) {
                        (activity as? VideoPlayerActivity)?.onVideoSizeChanged(videoSize)
                    }
                }
            })
        }
        session.start()

        return dataBinding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        handlePlayerEvents()
        applyTopBarInsets()
        videoPlayerViewModel.start()
        startPlaybackPositionPersistence()
        getActivity(context)?.let { appUtil.hideSystemUI(it.window, dataBinding.root) }
        // 超时兜底：极端情况下 player 不进 READY/ERROR（如初始化异常），1.5s 后强制启动过渡，避免界面卡死
        dataBinding.root.postDelayed(transitionTimeout, 1500)
    }

    /** 共享元素过渡（缩略图→播放器）启动控制：保证 startPostponedEnterTransition 只调一次。
     *  由 player STATE_READY/ENDED/IDLE、onPlayerError、onViewCreated 1.5s 超时三路触发。 */
    private var sharedElementTransitionStarted = false
    private fun maybeStartPostponedTransition() {
        if (sharedElementTransitionStarted) return
        sharedElementTransitionStarted = true
        activity?.startPostponedEnterTransition()
    }

    /**
     * 顶部控制栏补 status bar / 刘海安全区 inset（沉浸式下系统栏可见时也不被遮挡）。
     * - base 为常量（不取 v.padding），避免反复 dispatch 时 padding 累加；
     * - 四向都补 inset，横屏刘海/挖孔在左/右时左右按钮不贴危险区；
     * - 显式 requestApplyInsets，触发沉浸式下首次 inset 派发。
     */
    private fun applyTopBarInsets() {
        val base = (TOP_BAR_PADDING_DP * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(dataBinding.topBar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(
                left = base + bars.left,
                top = base + bars.top,
                right = base + bars.right,
                bottom = base
            )
            dataBinding.videoView.findViewById<View>(R.id.player_bottom_controls).updatePadding(
                left = (16 * resources.displayMetrics.density).toInt() + bars.left,
                right = (16 * resources.displayMetrics.density).toInt() + bars.right,
                bottom = (8 * resources.displayMetrics.density).toInt() + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(dataBinding.topBar)
    }

    private fun getActivity(context: Context?): Activity? {
        if (context == null) {
            return null
        } else if (context is ContextWrapper) {
            return if (context is Activity) {
                context
            } else {
                getActivity(context.baseContext)
            }
        }
        return null
    }

    override fun onDestroyView() {
        gestureFeedbackHideRunnable?.let { dataBinding.root.removeCallbacks(it) }
        gestureFeedbackHideRunnable = null
        dataBinding.gestureFeedback.animate().cancel()
        dataBinding.videoView.setOnTouchListener(null)
        finishTouchGestures(showFeedback = false)
        val session = activeSession
        session?.positions?.persist(force = true, reason = PlaybackSaveReason.DESTROY_VIEW)
        stopPlaybackPositionPersistence()
        errorDialog?.dismiss()
        errorDialog = null
        dataBinding.root.removeCallbacks(transitionTimeout)
        clearRecoveryTimeout()
        if (session != null) presentation.close(session.player)
        getActivity(context)?.let { appUtil.showSystemUI(it.window, dataBinding.root) }
        videoPlayerViewModel.stop()
        dataBinding.videoView.player = null
        activeSession = null
        session?.release()
        binding = null
        super.onDestroyView()
    }

    private val navigationIconClickListener = View.OnClickListener {
        handleClose()
    }

    private fun handlePlayerEvents() {
        videoPlayerViewModel.stopPlayerEvent.observe(viewLifecycleOwner) {
            activeSession?.player?.stop()
        }
    }

    private fun tryRefreshExpiredRemoteUrl(session: PlayerMediaSession, error: PlaybackException): Boolean {
        if (!urlRefresh.claim(session.input, findHttpResponseCode(error))) return false
        val input = session.input
        val resumePosition = session.player.currentPosition.coerceAtLeast(0L)
        val refresh = urlRefresh
        viewLifecycleOwner.lifecycleScope.launch {
            val next = refresh.refresh(input)
            if (!isAdded || closing || activeSession !== session || session.input !== input) return@launch
            if (next == null) {
                AppLogger.w("PLAYER_REFRESH: unable to resolve kind=${input.kind}")
                showRefreshFailedDialog()
                return@launch
            }
            videoPlayerViewModel.videoUrl.set(next.url)
            videoPlayerViewModel.videoHeaders.set(next.headers)
            session.reprepare(next, resumePosition, play = !presentation.isStopped)
            AppLogger.d("PLAYER_REFRESH: refreshed kind=${next.kind} superX=${next.superX}")
        }
        return true
    }

    private fun showRefreshFailedDialog() {
        if (!isAdded || playbackErrorDialogShown) return
        playbackErrorDialogShown = true
        errorDialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.player_playback_error_title)
            .setMessage(R.string.player_error_refresh_failed)
            .setPositiveButton(android.R.string.ok) { dialog, _ -> dialog.dismiss() }
            .setOnDismissListener { dialog ->
                if (errorDialog === dialog) {
                    errorDialog = null
                    playbackErrorDialogShown = false
                }
            }
            .show()
    }

    private fun showPlaybackError(error: PlaybackException) {
        if (!isAdded || playbackErrorDialogShown) return
        playbackErrorDialogShown = true
        val responseCode = findHttpResponseCode(error)
        val failure = PlaybackFailureClassifier.classify(error.errorCodeName, responseCode)
        val message = when (failure) {
            PlaybackFailureKind.HTTP_AUTHORIZATION -> R.string.player_error_http_authorization
            PlaybackFailureKind.MANIFEST -> R.string.player_error_manifest
            PlaybackFailureKind.DECODER -> R.string.player_error_decoder
            PlaybackFailureKind.DRM -> R.string.player_error_drm
            PlaybackFailureKind.NETWORK -> R.string.player_error_network
            PlaybackFailureKind.UNKNOWN -> R.string.player_playback_error
        }
        AppLogger.e(
            "PLAYER_ERROR: kind=$failure code=${error.errorCodeName} http=$responseCode " +
                "media=${activeSession?.input?.kind}"
        )
        errorDialog = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.player_playback_error_title))
            .setMessage(getString(message))
            .setPositiveButton(android.R.string.ok) { dialog, _ -> dialog.dismiss() }
            .setOnDismissListener { dialog ->
                if (errorDialog === dialog) {
                    errorDialog = null
                    playbackErrorDialogShown = false
                }
            }
            .show()
    }

    private fun findHttpResponseCode(error: Throwable): Int? {
        var current: Throwable? = error
        repeat(12) {
            if (current is HttpDataSource.InvalidResponseCodeException) {
                return current.responseCode
            }
            current = current?.cause
        }
        return null
    }

    private fun handleClose() {
        closePlayer()
    }

    /** UI 返回、系统返回和返回手势统一走这里，避免只有部分路径会落进度。 */
    fun closePlayer() {
        if (closing) return
        closing = true
        activeSession?.positions?.persist(force = true, reason = PlaybackSaveReason.PLAYER_BACK)
        videoPlayerViewModel.stop()
        (activity as? VideoPlayerActivity)?.finishPlayer()
    }

    override fun onPause() {
        activeSession?.positions?.persist(force = false, reason = PlaybackSaveReason.HOST_PAUSED)
        super.onPause()
    }

    private var positionUpdates: Job? = null

    private fun startPlaybackPositionPersistence() {
        val session = activeSession ?: return
        stopPlaybackPositionPersistence()
        positionUpdates = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && activeSession === session) {
                delay(POSITION_SAVE_INTERVAL_MS)
                if (activeSession !== session) return@launch
                session.positions.persist(force = false, reason = PlaybackSaveReason.PERIODIC)
            }
        }
    }

    private fun stopPlaybackPositionPersistence() {
        positionUpdates?.cancel()
        positionUpdates = null
    }

    private fun clearRecoveryTimeout() {
        recoveryTimeout?.let { dataBinding.root.removeCallbacks(it) }
        recoveryTimeout = null
    }

    fun onHostStopped() {
        val session = activeSession ?: return
        if (!presentation.stop(session.player)) return
        session.positions.persist(force = true, reason = PlaybackSaveReason.HOST_STOPPED)
        clearRecoveryTimeout()
        dataBinding.videoView.player = null
        session.player.pause()
    }

    fun onHostStarted() {
        val session = activeSession ?: return
        val ticket = presentation.start() ?: return
        val snapshot = presentation.pendingStart(ticket) ?: return
        dataBinding.videoView.player = session.player
        session.player.seekTo(snapshot.positionMs)
        session.player.playWhenReady = snapshot.shouldResumePlayback
        val timeout = Runnable {
            if (activeSession !== session) return@Runnable
            val recovery = presentation.claimTimeout(ticket) ?: return@Runnable
            dataBinding.videoView.player = null
            session.reprepare(
                session.input, recovery.positionMs, recovery.shouldResumePlayback, resetSurface = true
            )
            dataBinding.videoView.player = session.player
            AppLogger.d("PLAYER_SURFACE_RECOVERY: reprepared player after foreground frame timeout")
        }
        recoveryTimeout = timeout
        dataBinding.root.postDelayed(timeout, 1_500L)
    }

    /** Secondary playback settings share one entry in the fullscreen header. */
    private fun showOverflowMenu() {
        val popup = PopupMenu(requireContext(), dataBinding.btnMore)
        popup.menu.apply {
            add(0, MENU_SPEED, 0, "${getString(R.string.player_speed_title)} · ${formatSpeed(player.playbackParameters.speed)}×")
            add(0, MENU_ASPECT, 1, getString(R.string.player_aspect_title))
            add(0, MENU_TRACKS, 2, getString(R.string.player_tracks))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(0, MENU_PIP, 3, getString(R.string.player_pip))
            }
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_SPEED -> { showSpeedPicker(); true }
                MENU_ASPECT -> { showAspectPicker(); true }
                MENU_TRACKS -> { showTracksPicker(); true }
                MENU_PIP -> { (activity as? VideoPlayerActivity)?.enterPipIfPossible(); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun showAspectPicker() {
        // Keep the explanation that cropping removes the edges of the video.
        val labels = arrayOf(
            getString(R.string.player_aspect_fit),
            getString(R.string.player_aspect_fill),
            getString(R.string.player_aspect_crop)
        )
        val modes = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        )
        val current = when (dataBinding.videoView.resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> 1
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> 2
            else -> 0
        }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.player_aspect_title))
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dataBinding.videoView.resizeMode = modes[which]
                dialog.dismiss()
            }
            .show()
    }

    private fun showSpeedPicker() {
        val labels = arrayOf("0.5x", "1.0x", "1.25x", "1.5x", "2.0x")
        val values = floatArrayOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f)
        val current = player.playbackParameters.speed
        val checked = values.indexOfFirst { it == current }.coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.player_speed_title))
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val speed = values[which]
                player.playbackParameters = PlaybackParameters(speed)
                dialog.dismiss()
            }
            .show()
    }

    private fun formatSpeed(speed: Float): String {
        return if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()
    }

    private fun showTracksPicker() {
        val tracks = player.currentTracks
        data class TrackOption(val group: TrackGroup, val type: Int, val index: Int, val label: String)
        val options = mutableListOf<TrackOption>()

        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO && group.type != C.TRACK_TYPE_TEXT) continue
            val typePrefix = if (group.type == C.TRACK_TYPE_AUDIO) {
                getString(R.string.player_audio_prefix)
            } else {
                getString(R.string.player_sub_prefix)
            }
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val label = listOfNotNull(fmt.label, fmt.language)
                    .joinToString(" ").ifBlank { getString(R.string.player_track_fallback, options.size + 1) }
                options += TrackOption(group.mediaTrackGroup, group.type, i, "$typePrefix: $label")
            }
        }

        if (options.isEmpty()) {
            Toast.makeText(context, getString(R.string.player_no_tracks), Toast.LENGTH_SHORT).show()
            return
        }

        val items = options.map { it.label }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.player_tracks_title))
            .setItems(items) { _, which ->
                val opt = options[which]
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    // 先恢复该类型（曾用"关闭字幕"禁用过 text，重选字幕时需重新 enable）
                    .setTrackTypeDisabled(opt.type, false)
                    .setOverrideForType(TrackSelectionOverride(opt.group, opt.index))
                    .build()
            }
            .setNegativeButton(getString(R.string.player_disable_subtitles)) { _, _ ->
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            }
            .show()
    }
}
