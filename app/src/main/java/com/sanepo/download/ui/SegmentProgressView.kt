package com.sanepo.download.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.sanepo.download.R
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.SegmentState

/** Renders PC-IDM style parallel byte segment lanes filling concurrently across task width. */
class SegmentProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var segments: List<SegmentState> = emptyList()
    private var status: DownloadStatus = DownloadStatus.QUEUED
    private var fallbackFraction: Float = 0f

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val slotRect = RectF()
    private val fillRect = RectF()

    fun setProgressData(
        segmentList: List<SegmentState>,
        taskStatus: DownloadStatus,
        overallPercent: Int
    ) {
        segments = segmentList
        status = taskStatus
        fallbackFraction = (overallPercent.coerceIn(0, 100) / 100f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val cTrack = ContextCompat.getColor(context, R.color.bg_keycap)
        val cBorder = ContextCompat.getColor(context, R.color.stroke_subtle)
        val cAccent = ContextCompat.getColor(context, R.color.accent_fill)
        val cLive = ContextCompat.getColor(context, R.color.status_live)
        val cWarn = ContextCompat.getColor(context, R.color.status_warn)
        val cErr = ContextCompat.getColor(context, R.color.status_err)

        val activeFillColor = when (status) {
            DownloadStatus.COMPLETED -> cLive
            DownloadStatus.FAILED -> cErr
            DownloadStatus.PAUSED,
            DownloadStatus.PAUSED_WAITING_WIFI,
            DownloadStatus.PAUSED_WAITING_NETWORK,
            DownloadStatus.PAUSED_LOW_BATTERY -> cWarn
            else -> cAccent
        }

        val count = if (segments.isNotEmpty()) minOf(16, segments.size) else 1
        val gapPx = if (count > 1) 2.5f * density else 0f
        val totalGaps = gapPx * (count - 1)
        val cellW = maxOf(2f * density, (w - totalGaps) / count)
        val cornerR = 3f * density

        trackPaint.color = cTrack
        borderPaint.color = cBorder
        borderPaint.strokeWidth = 0.8f * density

        var curX = 0f
        for (i in 0 until count) {
            val endX = if (i == count - 1) w else curX + cellW
            slotRect.set(curX, 0f, endX, h)
            canvas.drawRoundRect(slotRect, cornerR, cornerR, trackPaint)

            val segFrac = if (segments.isNotEmpty()) {
                val seg = segments[i]
                if (seg.endByte >= seg.startByte && seg.lengthBytes() > 0L) {
                    seg.progressFraction()
                } else {
                    fallbackFraction
                }
            } else {
                fallbackFraction
            }

            if (segFrac > 0f) {
                val fillW = (endX - curX) * segFrac
                fillRect.set(curX, 0f, curX + maxOf(2f * density, fillW), h)
                fillPaint.color = if (segments.getOrNull(i)?.active == true && status == DownloadStatus.DOWNLOADING) {
                    cAccent
                } else if (segFrac >= 0.999f && count > 1 && status == DownloadStatus.DOWNLOADING) {
                    cLive
                } else {
                    activeFillColor
                }
                canvas.drawRoundRect(fillRect, cornerR, cornerR, fillPaint)
            }

            canvas.drawRoundRect(slotRect, cornerR, cornerR, borderPaint)
            curX = endX + gapPx
        }
    }
}
