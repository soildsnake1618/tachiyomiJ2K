package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.widget.Toast
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.translator.ReaderTranslationSession
import eu.kanade.tachiyomi.ui.reader.translator.TranslatedBubbleOverlayView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.view.isVisible
import coil.dispose
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerConfig
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonSubsamplingImageView
import eu.kanade.tachiyomi.util.system.GLUtil
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonSubsamplingImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        @AttrRes defStyleAttrs: Int = 0,
        @StyleRes defStyleRes: Int = 0,
        private val isWebtoon: Boolean = false,
    ) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {
        protected var pageView: View? = null

        private var config: Config? = null

        private val translationScope = MainScope()
        private var translationJob: Job? = null
        private var translationSession: ReaderTranslationSession? = null
        private var translationPage: ReaderPage? = null
        private var translationEligible = false
        private var overlay: TranslatedBubbleOverlayView? = null

        fun bindTranslation(session: ReaderTranslationSession, page: ReaderPage, eligible: Boolean) {
            translationSession = session
            translationPage = page
            translationEligible = eligible
            beginTranslation()
        }

        private fun beginTranslation() {
            translationJob?.cancel()
            overlay?.clear()
            val session = translationSession ?: return
            val page = translationPage ?: return
            if (!isAttachedToWindow) return
            translationJob = translationScope.launch {
                session.state.collectLatest { state ->
                    overlay?.clear()
                    if (!state.config.enabled || state.config.apiKey.isBlank() || !session.isSelected(page)) return@collectLatest
                    val image = pageView as? SubsamplingScaleImageView
                    if (!translationEligible || state.spread || image == null) {
                        Toast.makeText(context, "Dịch AI: dùng trang đơn, tắt cắt viền/chia trang.", Toast.LENGTH_SHORT).show()
                        return@collectLatest
                    }
                    if (!image.isReady) return@collectLatest
                    try {
                        val result = session.translate(page, state.config)
                        if (!session.isSelected(page) || state.config != session.state.value.config) return@collectLatest
                        val layer = overlay ?: TranslatedBubbleOverlayView(context).also {
                            it.isClickable = false
                            it.isFocusable = false
                            addView(it, MATCH_PARENT, MATCH_PARENT)
                            overlay = it
                        }
                        layer.imageBounds = {
                            val current = pageView as? SubsamplingScaleImageView
                            if (current == null || !current.isReady) null else {
                                val start = current.sourceToViewCoord(0f, 0f)
                                val end = current.sourceToViewCoord(current.sWidth.toFloat(), current.sHeight.toFloat())
                                if (start == null || end == null) null else RectF(
                                    start.x + current.left, start.y + current.top,
                                    end.x + current.left, end.y + current.top,
                                )
                            }
                        }
                        layer.bringToFront()
                        layer.setBubbles(result.bubbles)
                        session.prefetchAfter(page, state.config)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message ?: "Dịch AI thất bại.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            beginTranslation()
        }

        override fun onDetachedFromWindow() {
            translationJob?.cancel()
            overlay?.clear()
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            overlay?.invalidate()
        }

        var onImageLoaded: (() -> Unit)? = null
        var onImageLoadError: (() -> Unit)? = null
        var onScaleChanged: ((newScale: Float) -> Unit)? = null
        var onViewClicked: (() -> Unit)? = null

        open fun onNeedsLandscapeZoom() { }

        @CallSuper
        open fun onImageLoaded() {
            onImageLoaded?.invoke()
            beginTranslation()
        }

        @CallSuper
        open fun onImageLoadError() {
            onImageLoadError?.invoke()
        }

        @CallSuper
        open fun onScaleChanged(newScale: Float) {
            onScaleChanged?.invoke(newScale)
            overlay?.invalidate()
        }

        @CallSuper
        open fun onViewClicked() {
            onViewClicked?.invoke()
        }

        fun setImage(
            drawable: Drawable,
            config: Config,
        ) {
            this.config = config
            translationJob?.cancel()
            translationPage = null
            overlay?.clear()
            if (drawable is Animatable) {
                prepareAnimatedImageView()
                setAnimatedImage(drawable, config)
            } else {
                prepareNonAnimatedImageView()
                setNonAnimatedImage(drawable, config)
            }
        }

        fun setImage(
            inputStream: InputStream,
            isAnimated: Boolean,
            config: Config,
        ) {
            this.config = config
            translationJob?.cancel()
            translationPage = null
            overlay?.clear()
            if (isAnimated) {
                prepareAnimatedImageView()
                setAnimatedImage(inputStream, config)
            } else {
                prepareNonAnimatedImageView()
                setNonAnimatedImage(inputStream, config)
            }
        }

        fun recycle() =
            pageView?.let {
                translationJob?.cancel()
                translationPage = null
                overlay?.clear()
                when (it) {
                    is SubsamplingScaleImageView -> it.recycle()
                    is AppCompatImageView -> it.dispose()
                }
                it.isVisible = false
            }

        private fun prepareNonAnimatedImageView() {
            if (pageView is SubsamplingScaleImageView) return
            removeView(pageView)

            pageView =
                if (isWebtoon) {
                    WebtoonSubsamplingImageView(context)
                } else {
                    SubsamplingScaleImageView(context)
                }.apply {
                    setMaxTileSize(GLUtil.maxTextureSize)
                    setDoubleTapZoomStyle(SubsamplingScaleImageView.ZOOM_FOCUS_CENTER)
                    setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
                    setMinimumTileDpi(180)
                    setOnStateChangedListener(
                        object : SubsamplingScaleImageView.OnStateChangedListener {
                            override fun onScaleChanged(
                                newScale: Float,
                                origin: Int,
                            ) {
                                this@ReaderPageImageView.onScaleChanged(newScale)
                            }

                            override fun onCenterChanged(
                                newCenter: PointF?,
                                origin: Int,
                            ) {
                                this@ReaderPageImageView.overlay?.invalidate()
                            }
                        },
                    )
                    setOnClickListener { this@ReaderPageImageView.onViewClicked() }
                }
            addView(pageView, MATCH_PARENT, MATCH_PARENT)
        }

        protected fun SubsamplingScaleImageView.setupZoom(config: Config?) {
            // 5x zoom
            maxScale = scale * MAX_ZOOM_SCALE
            setDoubleTapZoomScale(scale * 2)

            config ?: return

            var centerV = 0f
            when (config.zoomStartPosition) {
                PagerConfig.ZoomType.Left -> {
                    setScaleAndCenter(scale, PointF(0f, 0f))
                }
                PagerConfig.ZoomType.Right -> {
                    setScaleAndCenter(scale, PointF(sWidth.toFloat(), 0f))
                    centerV = sWidth.toFloat()
                }
                PagerConfig.ZoomType.Center -> {
                    setScaleAndCenter(scale, center.also { it?.y = 0f })
                    centerV = center?.x ?: 0f
                }
            }
            val insetInfo = config.insetInfo ?: return
            val topInsets = insetInfo.topCutoutInset
            val bottomInsets = insetInfo.bottomCutoutInset
            if (insetInfo.cutoutBehavior == PagerConfig.CUTOUT_START_EXTENDED &&
                topInsets + bottomInsets > 0 &&
                insetInfo.isFullscreen
            ) {
                setScaleAndCenter(
                    scale,
                    PointF(centerV, height / (2f * scale)),
                )
            }
        }

        /**
         * Applies (or clears) the extend-past-cutout scale/pan behaviour for the given
         * [insetInfo]. Safe to call again on an already-loaded image, e.g. when fullscreen/
         * multi-window state changes, since it always resets extra space rather than leaving a
         * stale value from a previous call.
         */
        private fun SubsamplingScaleImageView.applyCutoutInsets(insetInfo: InsetInfo?) {
            insetInfo ?: return
            val topInsets = insetInfo.topCutoutInset
            val bottomInsets = insetInfo.bottomCutoutInset
            setExtendPastCutout(
                insetInfo.cutoutBehavior == PagerConfig.CUTOUT_START_EXTENDED &&
                    topInsets + bottomInsets > 0 &&
                    insetInfo.isFullscreen,
            )
            if (insetInfo.cutoutBehavior != PagerConfig.CUTOUT_IGNORE &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
                insetInfo.isFullscreen
            ) {
                val insets: WindowInsets? = insetInfo.insets
                setExtraSpace(
                    0f,
                    insets
                        ?.displayCutout
                        ?.boundingRectTop
                        ?.height()
                        ?.toFloat() ?: 0f,
                    0f,
                    insets
                        ?.displayCutout
                        ?.boundingRectBottom
                        ?.height()
                        ?.toFloat() ?: 0f,
                )
            } else {
                setExtraSpace(0f, 0f, 0f, 0f)
            }
        }

        /**
         * Re-applies cutout insets to an already-loaded image (e.g. after entering/exiting
         * multi-window mode) without reloading the image or resetting to the initial zoom-start
         * position.
         */
        fun refreshCutoutInsets(config: Config) {
            (pageView as? SubsamplingScaleImageView)?.apply {
                applyCutoutInsets(config.insetInfo)
                center?.let { setScaleAndCenter(scale, it) }
            }
        }

        private fun setNonAnimatedImage(
            image: Any,
            config: Config,
        ) = (pageView as? SubsamplingScaleImageView)?.apply {
            setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
            setMinimumScaleType(config.minimumScaleType)
            setMinimumDpi(1) // Just so that very small image will be fit for initial load
            setCropBorders(config.cropBorders)
            applyCutoutInsets(config.insetInfo)
            setOnImageEventListener(
                object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                    override fun onReady() {
                        // 5x zoom
                        setupZoom(config)
                        this@ReaderPageImageView.onNeedsLandscapeZoom()
                        this@ReaderPageImageView.onImageLoaded()
                    }

                    override fun onImageLoadError(e: Exception) {
                        this@ReaderPageImageView.onImageLoadError()
                    }
                },
            )

            when (image) {
                is Drawable -> {
                    val bitmap = (image as BitmapDrawable).bitmap
                    setImage(ImageSource.bitmap(bitmap))
                }
                is InputStream -> setImage(ImageSource.inputStream(image))
                else -> throw IllegalArgumentException("Not implemented for class ${image::class.simpleName}")
            }
            isVisible = true
        }

        private fun prepareAnimatedImageView() {
            if (pageView is AppCompatImageView) return
            removeView(pageView)

            pageView =
                if (isWebtoon) {
                    AppCompatImageView(context)
                } else {
                    PhotoView(context)
                }.apply {
                    adjustViewBounds = true

                    if (this is PhotoView) {
                        setScaleLevels(1F, 2F, MAX_ZOOM_SCALE)
                        // Force 2 scale levels on double tap
                        setOnDoubleTapListener(
                            object : GestureDetector.SimpleOnGestureListener() {
                                override fun onDoubleTap(e: MotionEvent): Boolean {
                                    if (scale > 1F) {
                                        setScale(1F, e.x, e.y, true)
                                    } else {
                                        setScale(2F, e.x, e.y, true)
                                    }
                                    return true
                                }

                                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                                    this@ReaderPageImageView.onViewClicked()
                                    return super.onSingleTapConfirmed(e)
                                }
                            },
                        )
                        setOnScaleChangeListener { _, _, _ ->
                            this@ReaderPageImageView.onScaleChanged(scale)
                        }
                    }
                }
            addView(pageView, MATCH_PARENT, MATCH_PARENT)
        }

        private fun setAnimatedImage(
            image: Any,
            config: Config,
        ) = (pageView as? AppCompatImageView)?.apply {
            if (this is PhotoView) {
                setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
            }

            val data =
                when (image) {
                    is Drawable -> image
                    is InputStream -> ByteBuffer.wrap(image.readBytes())
                    else -> throw IllegalArgumentException("Not implemented for class ${image::class.simpleName}")
                }
            val request =
                ImageRequest
                    .Builder(context)
                    .data(data)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .target(
                        onSuccess = { result ->
                            setImageDrawable(result)
                            (result as? Animatable)?.start()
                            isVisible = true
                            this@ReaderPageImageView.onImageLoaded()
                        },
                        onError = {
                            this@ReaderPageImageView.onImageLoadError()
                        },
                    ).crossfade(false)
                    .build()
            context.imageLoader.enqueue(request)
        }

        private fun Int.getSystemScaledDuration(): Int = (this * context.animatorDurationScale).toInt().coerceAtLeast(1)

        /**
         * All of the config except [zoomDuration] will only be used for non-animated image.
         */
        data class Config(
            val zoomDuration: Int,
            val minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE,
            val cropBorders: Boolean = false,
            val zoomStartPosition: PagerConfig.ZoomType = PagerConfig.ZoomType.Center,
            val landscapeZoom: Boolean = false,
            val insetInfo: InsetInfo? = null,
            val hingeGapSize: Int = 0,
        )

        data class InsetInfo(
            val cutoutBehavior: Int,
            val topCutoutInset: Float,
            val bottomCutoutInset: Float,
            val isFullscreen: Boolean,
            val insets: WindowInsets?,
        )
    }

private const val MAX_ZOOM_SCALE = 5F
