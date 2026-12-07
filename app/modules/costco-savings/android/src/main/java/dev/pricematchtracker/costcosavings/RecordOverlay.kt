package dev.pricematchtracker.costcosavings

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView

/**
 * What the owner sees while receipts are being recorded: a lime green border around the screen and a
 * small "Done" button they can drag out of the way. Both are accessibility overlay windows of
 * the service (no extra permission); the border lets touches through, only the button takes
 * them. The overlays belong to this app, so the recording never reads them as Costco text.
 */
internal class RecordOverlay(
  private val service: AccessibilityService,
  private val onDone: () -> Unit,
) {
  private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
  private val density = service.resources.displayMetrics.density
  private var border: View? = null
  private var button: TextView? = null

  /** Shows the border and the button (or just updates the button's label if already shown). */
  fun show(receipts: Int) {
    val label = if (receipts > 0) "Done ($receipts)" else "Done"
    if (border == null) addBorder()
    if (button == null) addButton(label) else button?.text = label
  }

  fun hide() {
    border?.let { remove(it) }
    button?.let { remove(it) }
    border = null
    button = null
  }

  private fun dp(value: Int): Int = (value * density).toInt()

  private fun remove(view: View) {
    try {
      windowManager.removeView(view)
    } catch (e: Exception) {
      // Already gone (the service was stopped by the system).
    }
  }

  private fun addBorder() {
    val view = BorderView(service, dp(BORDER_DP).toFloat(), dp(CORNER_DP).toFloat())
    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
      )
    try {
      windowManager.addView(view, params)
      border = view
    } catch (e: Exception) {
      ReaderSession.log("Couldn't draw the border: ${e.javaClass.simpleName}")
    }
  }

  @SuppressLint("ClickableViewAccessibility")
  private fun addButton(label: String) {
    val view =
      TextView(service).apply {
        text = label
        setTextColor(Color.BLACK)
        textSize = 16f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(22), dp(12), dp(22), dp(12))
        background =
          GradientDrawable().apply {
            setColor(LIME)
            cornerRadius = dp(28).toFloat()
          }
        elevation = dp(6).toFloat()
      }
    val params =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
      )
    // Measured from the top right corner, so dragging moves it by the finger's distance.
    params.gravity = Gravity.TOP or Gravity.END
    params.x = dp(12)
    params.y = (service.resources.displayMetrics.heightPixels * START_Y).toInt()

    val slop = ViewConfiguration.get(service).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    var startX = 0
    var startY = 0
    var dragging = false
    view.setOnTouchListener { _, event ->
      when (event.action) {
        MotionEvent.ACTION_DOWN -> {
          downX = event.rawX
          downY = event.rawY
          startX = params.x
          startY = params.y
          dragging = false
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = event.rawX - downX
          val dy = event.rawY - downY
          if (dragging || dx * dx + dy * dy > slop * slop) {
            dragging = true
            params.x = (startX - dx).toInt().coerceAtLeast(0)
            params.y = (startY + dy).toInt().coerceAtLeast(0)
            try {
              windowManager.updateViewLayout(view, params)
            } catch (e: Exception) {
              // Removed while dragging.
            }
          }
        }
        MotionEvent.ACTION_UP -> if (!dragging) onDone()
      }
      true
    }
    try {
      windowManager.addView(view, params)
      button = view
    } catch (e: Exception) {
      ReaderSession.log("Couldn't draw the Done button: ${e.javaClass.simpleName}")
    }
  }

  private class BorderView(context: Context, private val stroke: Float, private val corner: Float) :
    View(context) {
    private val paint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = LIME
      }

    override fun onDraw(canvas: Canvas) {
      val half = stroke / 2f
      canvas.drawRoundRect(half, half, width - half, height - half, corner, corner, paint)
    }
  }

  companion object {
    private val LIME = Color.parseColor("#32CD32")
    private const val BORDER_DP = 5
    private const val CORNER_DP = 20
    // The button starts at this fraction of the screen's height, on the right edge.
    private const val START_Y = 0.62f
  }
}
