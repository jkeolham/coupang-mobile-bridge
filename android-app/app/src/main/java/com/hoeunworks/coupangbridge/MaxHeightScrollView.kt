package com.hoeunworks.coupangbridge

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * v2.14: 설정 패널용 ScrollView.
 *
 * 내용 높이가 화면 높이의 일정 비율(기본 50%)을 넘으면 그 높이에서 잘리고 안에서 스크롤됩니다.
 * 설정 패널을 펼쳐도 WebView 가 완전히 가려지지 않게 하기 위함입니다.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.scrollViewStyle
) : ScrollView(context, attrs, defStyleAttr) {

    /** 화면 높이 대비 최대 높이 비율 (0.50 = 50%) */
    var maxHeightRatio: Float = 0.50f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = (resources.displayMetrics.heightPixels * maxHeightRatio).toInt()
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val size = MeasureSpec.getSize(heightMeasureSpec)
        val capped = when {
            mode == MeasureSpec.UNSPECIFIED -> limit
            size > 0 -> minOf(size, limit)
            else -> limit
        }
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST))
    }
}
