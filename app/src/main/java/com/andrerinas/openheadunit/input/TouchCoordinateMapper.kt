package com.andrerinas.openheadunit.input

import com.andrerinas.openheadunit.utils.Settings
import kotlin.math.roundToInt

data class TouchCoordinate(
    val x: Int,
    val y: Int
)

object TouchCoordinateMapper {
    const val DOCK_HEIGHT_FRAC = 0.155f
    const val DOCK_ICON_LEFT_FRAC = 0.42f
    const val DOCK_ICON_RIGHT_FRAC = 0.63f
    const val DOCK_GAP_SAMPLE_X = 0.78f

    fun map(
        rawX: Float,
        rawY: Float,
        inputSurfaceWidth: Float,
        inputSurfaceHeight: Float,
        negotiatedWidth: Int,
        negotiatedHeight: Int,
        marginWidth: Float,
        marginHeight: Float,
        fitMode: Settings.VideoFitMode,
        hudMirroring: Boolean,
        dockShiftLeft: Float = 0f
    ): TouchCoordinate {
        val surfaceW = inputSurfaceWidth.coerceAtLeast(1f)
        val surfaceH = inputSurfaceHeight.coerceAtLeast(1f)
        val px = if (hudMirroring) surfaceW - rawX else rawX

        val uiW = negotiatedWidth - marginWidth
        val uiH = negotiatedHeight - marginHeight
        // Android Auto draws at the buffer's top-left and leaves the announced margin at the
        // bottom, measured from the coordinate it logged receiving. Centring the canvas here put
        // every tap half the margin low, one control down. The renderer's centre pivot and the
        // symmetric insets both suggest otherwise; neither describes what the phone does.

        val videoX: Float
        val videoY: Float

        if (fitMode == Settings.VideoFitMode.FILL) {
            videoX = (px / surfaceW) * uiW
            videoY = (rawY / surfaceH) * uiH
        } else {
            val uiRatio = uiW / uiH
            val viewRatio = surfaceW / surfaceH

            var displayedUiW = surfaceW
            var displayedUiH = surfaceH

            // CONTAIN picks the smaller fit (letterboxed, <= surface); COVER picks the larger
            // fit (cropped, >= surface) - same shape of math, opposite branch selection.
            val screenIsRelativelyWider = viewRatio > uiRatio
            val matchWidthToHeight = if (fitMode == Settings.VideoFitMode.COVER) !screenIsRelativelyWider else screenIsRelativelyWider

            if (matchWidthToHeight) {
                displayedUiW = surfaceH * uiRatio
            } else {
                displayedUiH = surfaceW / uiRatio
            }

            val uiLeft = (surfaceW - displayedUiW) / 2f
            val uiTop = (surfaceH - displayedUiH) / 2f

            val localX = px - uiLeft
            val localY = rawY - uiTop

            videoX = (localX / displayedUiW) * uiW
            videoY = (localY / displayedUiH) * uiH
        }

        var finalVideoX = videoX
        if (dockShiftLeft > 0.001f && surfaceW > surfaceH && uiW > 0f && uiH > 0f) {
            val nx = finalVideoX / uiW
            val nyFromBottom = 1f - (videoY / uiH)
            if (nyFromBottom <= DOCK_HEIGHT_FRAC) {
                val dstL = DOCK_ICON_LEFT_FRAC - dockShiftLeft
                val dstR = DOCK_ICON_RIGHT_FRAC - dockShiftLeft
                finalVideoX = when {
                    nx in dstL..dstR -> (nx + dockShiftLeft) * uiW
                    nx in DOCK_ICON_LEFT_FRAC..DOCK_ICON_RIGHT_FRAC -> DOCK_GAP_SAMPLE_X * uiW
                    else -> finalVideoX
                }
            }
        }

        return TouchCoordinate(
            x = finalVideoX.roundToInt().coerceIn(0, negotiatedWidth),
            y = videoY.roundToInt().coerceIn(0, negotiatedHeight)
        )
    }
}
