package dev.pricematchtracker.costcosavings

internal const val COSTCO_PACKAGE = "com.costco.app.android"
internal const val MODE_SAVINGS = "savings"
internal const val MODE_RECEIPTS = "receipts"
internal const val MODE_RECORD = "record"
// Online orders: the owner opens and scrolls them; whole screens of text are kept (ADR 0011).
internal const val MODE_ORDERS = "orders"

/** Modes where the owner drives the Costco app and the service only keeps what is on screen. */
internal fun isRecordMode(mode: String) = mode == MODE_RECORD || mode == MODE_ORDERS

/** One piece of text on the Costco app's screen and where it is, in screen pixels. */
internal data class TextLine(
  val text: String,
  val left: Int,
  val top: Int,
  val right: Int,
  val bottom: Int,
)

/**
 * The current reading, shared by the module (which starts it and reports it to JavaScript)
 * and the accessibility service (which does it). Both run in the app's process.
 */
internal object ReaderSession {
  enum class State(val js: String) {
    IDLE("idle"),
    RUNNING("running"),
    DONE("done"),
    FAILED("failed"),
    CANCELLED("cancelled"),
  }

  private const val MAX_TRACE = 60

  /** A reading stops on its own when it finds nothing new for this long... */
  const val IDLE_TIMEOUT_MS = 90 * 1000L

  /** ...or after this long in all, so the service can't be left active. */
  const val MAX_MS = 8 * 60 * 1000L

  /** Recording while the owner scrolls: they set the pace, so allow longer pauses and runs. */
  const val RECORD_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
  const val RECORD_MAX_MS = 20 * 60 * 1000L

  @Volatile var state = State.IDLE
    private set

  @Volatile var step = ""

  /** "savings" (Warehouse Savings) or "receipts" (warehouse receipts). */
  @Volatile var mode = MODE_SAVINGS
    private set

  /** Something the owner should know about a finished reading, or "". */
  @Volatile var note = ""

  @Volatile var error = ""
    private set

  /** Changes with every reading, so the service knows to start fresh. */
  @Volatile var runId = 0
    private set

  @Volatile private var startedAt = 0L

  @Volatile private var progressAt = 0L

  private val pages = mutableListOf<List<TextLine>>()

  /** What the reader did, newest last, so a reading that goes wrong can be diagnosed. */
  private val trace = ArrayDeque<String>()

  /** Receipts read so far, each as its pages in scroll order. */
  private val receipts = mutableListOf<List<List<TextLine>>>()
  private var receipt: MutableList<List<TextLine>>? = null

  /**
   * Recording: the receipt being recorded read whole, in sight or not, when the Costco app
   * has all of its text. Kept as a second reading of the same receipt; the app keeps
   * whichever of the two reads more cleanly.
   */
  private var whole: List<TextLine>? = null

  @Synchronized
  fun begin(now: Long, mode: String = MODE_SAVINGS) {
    this.mode = mode
    pages.clear()
    receipts.clear()
    receipt = null
    whole = null
    trace.clear()
    note = ""
    error = ""
    step = "opening"
    startedAt = now
    progressAt = now
    runId += 1
    state = State.RUNNING
  }

  fun isActive(now: Long): Boolean {
    val recording = isRecordMode(mode)
    val idle = if (recording) RECORD_IDLE_TIMEOUT_MS else IDLE_TIMEOUT_MS
    val max = if (recording) RECORD_MAX_MS else MAX_MS
    return state == State.RUNNING && now - progressAt < idle && now - startedAt < max
  }

  /** New offers were read: keep going. */
  fun progress(now: Long) {
    progressAt = now
  }

  @Synchronized
  fun addPage(page: List<TextLine>) {
    if (state == State.RUNNING) pages.add(page)
  }

  @Synchronized
  fun pageCount(): Int = pages.size

  @Synchronized
  fun log(step: String) {
    if (trace.lastOrNull() == step) return
    trace.addLast(step)
    while (trace.size > MAX_TRACE) trace.removeFirst()
  }

  @Synchronized
  fun startReceipt() {
    receipt = mutableListOf()
    whole = null
  }

  @Synchronized
  fun setWholeReceipt(page: List<TextLine>) {
    if (receipt != null && page.size > (whole?.size ?: 0)) whole = page
  }

  @Synchronized
  fun addReceiptPage(page: List<TextLine>) {
    if (state == State.RUNNING) receipt?.add(page)
  }

  @Synchronized
  fun receiptPageCount(): Int = receipt?.size ?: 0

  @Synchronized
  fun endReceipt() {
    val r = receipt ?: return
    if (r.isNotEmpty()) receipts.add(r.toList())
    whole?.let { receipts.add(listOf(it)) }
    whole = null
    receipt = null
  }

  @Synchronized
  fun receiptCount(): Int = receipts.size

  /** Whether a receipt is being read or recorded. */
  @Synchronized
  fun inReceipt(): Boolean = receipt != null

  /** Drops the receipt being read, such as a gas station receipt. */
  @Synchronized
  fun discardReceipt() {
    whole = null
    receipt = null
  }

  @Synchronized
  fun finish() {
    if (state == State.RUNNING) state = State.DONE
  }

  @Synchronized
  fun fail(message: String) {
    if (state == State.RUNNING) {
      error = message
      state = State.FAILED
    }
  }

  @Synchronized
  fun cancel() {
    if (state == State.RUNNING) state = State.CANCELLED
  }

  @Synchronized
  fun reset() {
    pages.clear()
    trace.clear()
    receipts.clear()
    receipt = null
    note = ""
    error = ""
    step = ""
    state = State.IDLE
  }

  /** What JavaScript sees. No nulls: every value is a string, number or list. */
  @Synchronized
  fun snapshot(): Map<String, Any> =
    mapOf(
      "state" to state.js,
      "mode" to mode,
      "step" to step,
      "error" to error,
      "note" to note,
      "pages" to pages.map(::pageOut),
      "receipts" to receipts.map { it.map(::pageOut) },
      "log" to trace.toList(),
    )

  private fun pageOut(page: List<TextLine>): List<Map<String, Any>> =
    page.map { line ->
      mapOf(
        "text" to line.text,
        "left" to line.left,
        "top" to line.top,
        "right" to line.right,
        "bottom" to line.bottom,
      )
    }
}
