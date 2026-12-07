package dev.pricematchtracker.costcosavings

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.Calendar

/**
 * Reads the Costco app when the owner asks for it ([ReaderSession] is running), then returns
 * to Price Match Tracker:
 * - Warehouse Savings: opens Warehouse → Warehouse Savings if it can, then reads the text on
 *   screen, scrolls, and repeats until the end of the list (ADR 0008).
 * - Receipts: opens Account → Orders & Purchases → Warehouse, then opens each in-warehouse
 *   receipt from the last 30 days, reads it to the bottom and closes it (ADR 0010).
 * The service only gets events from the Costco app (see res/xml/costco_savings_service.xml)
 * and does nothing at all between readings.
 */
class SavingsReaderService : AccessibilityService() {
  private val handler = Handler(Looper.getMainLooper())
  private var ticking = false
  private var runId = -1
  private var clicks = 0
  private var lastClickAt = 0L
  private var hinted = false
  private var stalePages = 0
  private val seenItems = mutableSetOf<String>()
  @Volatile private var lastEventAt = 0L

  // Receipts: cards already handled, the open receipt, and progress through the list.
  private val doneReceipts = mutableSetOf<String>()
  private val cardTypes = mutableMapOf<String, String>()
  private val listKeys = mutableSetOf<String>()
  private val receiptSeen = mutableSetOf<String>()
  private var receiptOpen = false
  private var receiptStale = 0
  private var receiptLines = 0
  private var otherWindowLogged = false
  // The card (its date) of the receipt being read, to find its text when Android says it's
  // out of sight; and whether the X has been clicked without seeing the title.
  private var receiptKey = ""

  // Recording: a capture is pending, the receipt being recorded (its barcode), the last page.
  private var recordPending = false
  private var recordId = ""
  private var recordCount = 0
  private var recordPages = 0
  private var lastRecordPage = ""
  private var hiddenCloseTried = false
  // The border and Done button shown while recording, and the check that keeps them right.
  private var overlay: RecordOverlay? = null
  private val overlayCheck = Runnable { checkOverlay() }
  private var listStale = 0
  private var listPagesTurned = 0
  // The receipt being opened: its card, when it was tapped and how many tries so far.
  private var openingKey = ""
  private var openingSince = 0L
  private val openTries = mutableMapOf<String, Int>()
  // A receipt window being closed: when the first try was and how many tries so far.
  private var closingSince = 0L
  private var closeTries = 0
  // Swipes back up to the receipt's title (and its X) before closing.
  private var scrollBacks = 0
  // The open receipt's scrolling area, kept for when its title has scrolled out of sight.
  private var receiptScroll: AccessibilityNodeInfo? = null
  // Whether the receipt list has been reached, and since when it's been out of sight.
  private var listSeen = false
  private var lostSince = 0L
  private var lostBack = false

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    lastEventAt = System.currentTimeMillis()
    if (ReaderSession.state == ReaderSession.State.RUNNING && isRecordMode(ReaderSession.mode)) {
      if (runId != ReaderSession.runId) startRun()
      scheduleRecord()
      return
    }
    if (ticking || ReaderSession.state != ReaderSession.State.RUNNING) return
    if (runId != ReaderSession.runId) startRun()
    ticking = true
    handler.postDelayed({ tick() }, FIRST_TICK_MS)
  }

  override fun onUnbind(intent: Intent?): Boolean {
    hideRecordOverlay()
    return super.onUnbind(intent)
  }

  override fun onInterrupt() {
    // Nothing to stop: readings are short and driven by tick().
  }

  private fun startRun() {
    runId = ReaderSession.runId
    clicks = 0
    lastClickAt = 0L
    hinted = false
    stalePages = 0
    seenItems.clear()
    doneReceipts.clear()
    cardTypes.clear()
    listKeys.clear()
    receiptSeen.clear()
    receiptLines = 0
    receiptOpen = false
    receiptStale = 0
    listStale = 0
    otherWindowLogged = false
    receiptKey = ""
    hiddenCloseTried = false
    recordPending = false
    recordId = ""
    recordCount = 0
    recordPages = 0
    lastRecordPage = ""
    listPagesTurned = 0
    openingKey = ""
    openingSince = 0L
    openTries.clear()
    closingSince = 0L
    closeTries = 0
    scrollBacks = 0
    receiptScroll = null
    listSeen = false
    lostSince = 0L
    lostBack = false
  }

  /**
   * Runs one step of the reading. A mistake in a step ends the reading with what was read so
   * far and says what went wrong, instead of closing Price Match Tracker.
   */
  private fun tick() {
    try {
      step()
    } catch (e: Exception) {
      val at = e.stackTrace.firstOrNull { it.className.contains("costcosavings") }
      ReaderSession.log(
        "Stopped: ${e.javaClass.simpleName}: ${e.message}" + (at?.let { " (line ${it.lineNumber})" } ?: "")
      )
      try {
        ReaderSession.endReceipt()
        finish()
      } catch (_: Exception) {
        ticking = false
      }
    }
  }

  /** The card of the receipt being opened or read, or "". */
  private fun currentKey(): String = if (openingSince > 0) openingKey else receiptKey

  private fun step() {
    val now = System.currentTimeMillis()
    if (ReaderSession.state != ReaderSession.State.RUNNING || runId != ReaderSession.runId) {
      ticking = false
      return
    }
    if (!ReaderSession.isActive(now)) {
      // Out of time: keep what was read so the owner can still check and save it.
      val receipts = ReaderSession.mode == MODE_RECEIPTS
      ReaderSession.endReceipt()
      if (ReaderSession.pageCount() > 0 || ReaderSession.receiptCount() > 0) finish()
      else {
        ReaderSession.fail(
          if (receipts) "Couldn't find your receipts in the Costco app."
          else "Couldn't find Warehouse Savings in the Costco app."
        )
        stop()
      }
      return
    }

    val root = rootInActiveWindow
    if (root == null || root.packageName?.toString() != COSTCO_PACKAGE) {
      ReaderSession.step = "waiting"
      later(TICK_MS)
      return
    }

    if (ReaderSession.mode == MODE_RECEIPTS) {
      // A receipt can open in its own window, which isn't always the active one, and the list
      // behind it can still be the active window (it shows "View Receipt"), so look at every
      // Costco window: one showing a receipt's title wins, then one showing its bottom lines.
      val lines = collect(root)
      val others =
        windows
          .mapNotNull { it.root }
          .filter { it.packageName?.toString() == COSTCO_PACKAGE && it != root }
          .map { it to collect(it) }
      val hasTitle = { l: List<TextLine> -> l.any { RECEIPT_TITLE.matches(it.text) } }
      val receiptRoot =
        if (hasTitle(lines)) null
        else
          (others.firstOrNull { hasTitle(it.second) }
            ?: others.firstOrNull { receiptShowing(it.first, it.second, hiddenTitle = false) }
              ?.takeIf { !receiptShowing(root, lines, hiddenTitle = false) }
            // A receipt whose text is all reported out of sight: the window holding its date.
            ?: currentKey().let { key ->
              if (key.isEmpty() || hasReceiptDate(root, key)) null
              else others.firstOrNull { hasReceiptDate(it.first, key) }
            })
            ?.first
      if (receiptRoot != null && !otherWindowLogged) {
        otherWindowLogged = true
        ReaderSession.log("Reading a receipt from another window")
      }
      if (receiptRoot != null) receiptsTick(receiptRoot, collect(receiptRoot), now)
      else receiptsTick(root, lines, now)
      return
    }
    val lines = collect(root)
    if (isSavingsList(lines)) {
      readPage(root, lines)
    } else {
      ReaderSession.step = "finding"
      navigate(root, lines, now)
      later(TICK_MS)
    }
  }

  private fun readPage(root: AccessibilityNodeInfo, lines: List<TextLine>) {
    ReaderSession.step = "reading"
    ReaderSession.addPage(lines)
    var fresh = 0
    for (line in lines) {
      val item = ITEM.matchEntire(line.text)?.groupValues?.get(1) ?: continue
      if (seenItems.add(item)) fresh += 1
    }
    stalePages = if (fresh == 0) stalePages + 1 else 0
    if (fresh > 0) ReaderSession.progress(System.currentTimeMillis())

    if (stalePages >= STALE_PAGES_TO_STOP || ReaderSession.pageCount() >= MAX_PAGES) {
      finish()
      return
    }
    val list = largestScrollable(root)
    if (list == null) {
      finish()
      return
    }
    // Swipe most of a screen, leaving an overlap so every line is whole on at least one page;
    // a full-page scroll (ACTION_SCROLL_FORWARD) can skip the lines at the page break.
    if (!swipeUp(list)) {
      if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
        // Can't scroll any further: this was the last page.
        finish()
        return
      }
      afterScroll()
    }
  }

  // ---------- recording (the owner opens and scrolls; nothing is tapped) ----------

  /** Captures the screen a moment after the Costco app changes, at most once per pause. */
  private fun scheduleRecord() {
    if (recordPending) return
    recordPending = true
    val scheduledAt = System.currentTimeMillis()
    handler.postDelayed({
      recordPending = false
      // Changes that came in while waiting were let through without a capture of their own;
      // capture once more after this one, so the screen where scrolling stopped (often the
      // bottom of a receipt) is never missed.
      val more = lastEventAt > scheduledAt
      try {
        record()
      } catch (e: Exception) {
        val at = e.stackTrace.firstOrNull { it.className.contains("costcosavings") }
        ReaderSession.log(
          "Skipped a screen: ${e.javaClass.simpleName}: ${e.message}" +
            (at?.let { " (line ${it.lineNumber})" } ?: "")
        )
      }
      if (more && ReaderSession.state == ReaderSession.State.RUNNING) scheduleRecord()
    }, RECORD_DELAY_MS)
  }

  /**
   * Keeps the receipt text on screen. A receipt starts when one shows (its title, its bottom
   * lines or its barcode) and ends when a receipt with another barcode shows, or when the
   * recording stops. Pages in between belong to it; the parser joins their overlaps.
   */
  private fun record() {
    val now = System.currentTimeMillis()
    if (ReaderSession.state != ReaderSession.State.RUNNING || !isRecordMode(ReaderSession.mode)) return
    if (!ReaderSession.isActive(now)) {
      endRecorded()
      ReaderSession.finish()
      stop()
      return
    }
    if (!hinted) {
      hinted = true
      ReaderSession.log("Recording: open each receipt and scroll to its bottom")
      val orders = ReaderSession.mode == MODE_ORDERS
      Toast.makeText(
        this,
        if (orders) {
          "Recording: open Account → Orders & Purchases → Online, open each order and scroll to its bottom. Tap Done when you're finished."
        } else {
          "Recording: open a receipt and scroll slowly to its bottom, then the next one. Tap Done when you're finished."
        },
        Toast.LENGTH_LONG,
      ).show()
      showRecordOverlay()
    }
    val roots =
      windows.mapNotNull { it.root }.filter { it.packageName?.toString() == COSTCO_PACKAGE }
        .ifEmpty { listOfNotNull(rootInActiveWindow).filter { it.packageName?.toString() == COSTCO_PACKAGE } }
    if (roots.isEmpty()) return
    if (ReaderSession.mode == MODE_ORDERS) {
      recordOrders(roots)
      return
    }
    // Without the receipt list's cards behind the receipt: their "Total $12.34" and warehouse
    // names mixed into receipts and threw off how screens were joined.
    val views = roots.map { r ->
      val cards = cardLines(r)
      r to collect(r).filter { it !in cards }
    }
    if (views.any { (_, l) -> l.any { it.text.equals("Gas Station Receipt", ignoreCase = true) } }) return

    // A receipt on screen: its title or bottom lines, in the window with the most receipt text.
    var page =
      views
        .filter { (_, l) -> l.any { RECEIPT_TITLE.matches(it.text) || RECEIPT_MARKER.containsMatchIn(it.text) } }
        .map { receiptText(it.second) }
        .maxByOrNull { it.size }
    // The middle of a receipt: no title or bottom lines, but receipt rows.
    if (page == null && ReaderSession.inReceipt()) {
      page = views.map { receiptText(it.second) }.filter { looksLikeReceipt(it) }.maxByOrNull { it.size }
    }
    // A receipt Android reports entirely out of sight (a short pharmacy receipt).
    if (page == null || page.size < MIN_RECEIPT_LINES) {
      val hidden = roots.map { hiddenReceiptBox(it) }.filter { it.isNotEmpty() }.maxByOrNull { it.size }
      if (hidden != null && barcodeOf(hidden) != null && hidden.size > (page?.size ?: 0)) {
        page = receiptText(hidden)
      }
    }
    if (page == null || page.size < MIN_RECEIPT_LINES) return

    val id = barcodeOf(page)
    if (ReaderSession.inReceipt() && id != null && recordId.isNotEmpty() && id != recordId) endRecorded()
    if (!ReaderSession.inReceipt()) {
      // Only a receipt's own lines start one, not stray rows.
      if (id == null && page.none { RECEIPT_TITLE.matches(it.text) || RECEIPT_MARKER.containsMatchIn(it.text) }) return
      ReaderSession.startReceipt()
      recordCount += 1
      recordPages = 0
      lastRecordPage = ""
      recordId = id ?: ""
      ReaderSession.log("Recording receipt $recordCount")
    }
    if (recordId.isEmpty() && id != null) recordId = id
    val key = page.joinToString("\n") { it.text }
    if (key == lastRecordPage || recordPages >= MAX_RECORD_PAGES) return
    lastRecordPage = key
    // The same receipt read whole, in the order its text is laid out, without positions:
    // Android gives text outside the receipt's visible strip no position at all, so the
    // bottom of some receipts was never read, however far it was scrolled. The app rebuilds
    // its rows from that order (frames of -1 mark such a reading).
    if (recordId.isNotEmpty()) {
      roots.map { receiptInOrder(it, recordId) }.maxByOrNull { it.size }
        ?.let { receiptText(it) }
        ?.takeIf { it.size >= MIN_RECEIPT_LINES }
        ?.let { ReaderSession.setWholeReceipt(it) }
    }
    ReaderSession.addReceiptPage(page)
    recordPages += 1
    ReaderSession.step = "recording"
    ReaderSession.progress(now)
  }

  /**
   * Online orders: keeps the text on each new screen as it is, in screen order, for the app to
   * show and for working out the orders' layout (ADR 0011). Nothing is filtered or parsed here.
   */
  private fun recordOrders(roots: List<AccessibilityNodeInfo>) {
    val page = roots.flatMap { collect(it) }.filter { it.text.isNotBlank() }
    if (page.size < MIN_ORDER_LINES) return
    val key = page.joinToString("\n") { it.text }
    if (key == lastRecordPage || recordPages >= MAX_RECORD_PAGES) return
    lastRecordPage = key
    ReaderSession.addPage(page)
    recordPages += 1
    ReaderSession.step = "recording"
    ReaderSession.progress(System.currentTimeMillis())
  }

  /** Ends the receipt being recorded, if any. */
  private fun endRecorded() {
    if (!ReaderSession.inReceipt()) return
    ReaderSession.log("Receipt $recordCount: $recordPages screens")
    ReaderSession.endReceipt()
    recordId = ""
    lastRecordPage = ""
  }

  // The red border and Done button: shown while recording and the Costco app is on screen.

  private fun recordingNow() =
    ReaderSession.state == ReaderSession.State.RUNNING && isRecordMode(ReaderSession.mode)

  private fun recordedCount() =
    if (ReaderSession.mode == MODE_ORDERS) {
      ReaderSession.pageCount()
    } else {
      ReaderSession.receiptCount() + if (ReaderSession.inReceipt()) 1 else 0
    }

  private fun showRecordOverlay() {
    val shown = overlay ?: RecordOverlay(this) { doneRecording() }.also { overlay = it }
    shown.show(recordedCount())
    handler.removeCallbacks(overlayCheck)
    handler.postDelayed(overlayCheck, OVERLAY_CHECK_MS)
  }

  private fun hideRecordOverlay() {
    handler.removeCallbacks(overlayCheck)
    overlay?.hide()
  }

  private fun checkOverlay() {
    try {
      if (!recordingNow()) {
        hideRecordOverlay()
        return
      }
      if (!ReaderSession.isActive(System.currentTimeMillis())) {
        // Nothing recorded for a long while: end it as record() does.
        endRecorded()
        ReaderSession.finish()
        stop()
        return
      }
      val costcoShowing = windows.any { it.root?.packageName?.toString() == COSTCO_PACKAGE }
      if (costcoShowing) overlay?.show(recordedCount()) else overlay?.hide()
    } catch (e: Exception) {
      ReaderSession.log("Overlay check skipped: ${e.javaClass.simpleName}: ${e.message}")
    }
    if (recordingNow()) handler.postDelayed(overlayCheck, OVERLAY_CHECK_MS)
  }

  /** The owner tapped Done: keeps what was recorded and returns to Price Match Tracker. */
  private fun doneRecording() {
    if (!recordingNow()) {
      hideRecordOverlay()
      return
    }
    ReaderSession.log("Done tapped")
    endRecorded()
    ReaderSession.finish()
    stop()
  }

  // ---------- receipts ----------

  private fun receiptsTick(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    // The title scrolls away with the receipt, so its bottom lines count too.
    // A closed receipt's title can stay in the window, out of sight: it only counts while a
    // receipt is being read or scrolled back to its X, never once a close has been sent and
    // never as a sign that a new one opened.
    val hiddenTitle = openingSince == 0L && (receiptOpen || (closingSince > 0 && closeTries == 0))
    val windowOpen =
      receiptShowing(root, lines, hiddenTitle) ||
        (openingSince == 0L && receiptOpen && hasReceiptDate(root, receiptKey))
    if (openingSince > 0) {
      val seen = lines.any { RECEIPT_TITLE.matches(it.text) }
      // A short receipt (a pharmacy one) can be open on screen while Android reports all of
      // its text out of sight; its own date line, found anywhere, shows it opened.
      if (seen || hasReceiptDate(root, openingKey)) {
        ReaderSession.log(if (seen) "Receipt window opened" else "Receipt window opened (text out of sight)")
        receiptKey = openingKey
        openingSince = 0
      } else if (now - openingSince < OPEN_TIMEOUT_MS) {
        later(TICK_MS)
        return
      } else {
        // The tap didn't open it: try once more with the other kind of tap, then move on.
        ReaderSession.log("Receipt $openingKey didn't open")
        ReaderSession.discardReceipt()
        receiptOpen = false
        openingSince = 0
        if ((openTries[openingKey] ?: 0) < MAX_OPEN_TRIES) doneReceipts.remove(openingKey)
      }
    }
    if (closingSince > 0) {
      if (!windowOpen) {
        closingSince = 0
        closeTries = 0
        scrollBacks = 0
        receiptScroll = null
        receiptKey = ""
        hiddenCloseTried = false
      } else if (now - closingSince < CLOSE_WAIT_MS) {
        later(TICK_MS)
        return
      } else if (closeTries < MAX_CLOSE_TRIES) {
        // Still open: try the next way of closing it instead of reading it again.
        closeWindow(root, lines)
        return
      } else {
        ReaderSession.log("Couldn't close the receipt window")
        finish()
        return
      }
    }
    if (windowOpen || lines.any { it.text.equals(VIEW_RECEIPT, ignoreCase = true) }) {
      lostSince = 0L
      lostBack = false
    }
    when {
      windowOpen -> readReceipt(root, lines, now)
      lines.any { it.text.equals(VIEW_RECEIPT, ignoreCase = true) } -> {
        listSeen = true
        readReceiptList(root, lines, now)
      }
      listSeen -> {
        // Neither the list nor a receipt: something is loading or a window is in the way.
        // Don't wander through the menus; wait for it to come back.
        if (lostSince == 0L) lostSince = now
        if (now - lostSince > LOST_BACK_MS && !lostBack) {
          // Not Back: in the Costco app it switches tabs. The idle timeout ends the reading.
          ReaderSession.log("Lost sight of the receipt list")
          lostBack = true
        }
        later(TICK_MS)
      }
      else -> {
        ReaderSession.step = "finding"
        navigateToReceipts(root, lines, now)
        later(TICK_MS)
      }
    }
  }

  /** Taps Account, then Orders & Purchases, then its Warehouse tab. */
  private fun navigateToReceipts(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    if (now - lastClickAt < CLICK_GAP_MS) return
    val onOrders =
      lines.any { it.text.equals("Orders and Purchases", ignoreCase = true) } ||
        lines.any { SHOWING.containsMatchIn(it.text) }
    val target =
      when {
        clicks >= MAX_CLICKS -> null
        // The tab near the top, not the Warehouse button in the bottom bar.
        onOrders -> topmostClickable(root, "Warehouse")
        else ->
          clickable(root, "Orders & Purchases")
            ?: clickable(root, "Orders and Purchases")
            ?: clickable(root, "Account")
      }
    if (target != null && (tapCenter(target) || target.performAction(AccessibilityNodeInfo.ACTION_CLICK))) {
      ReaderSession.log("Tapped ${if (onOrders) "the Warehouse tab" else "a menu item"} on the way to receipts")
      clicks += 1
      lastClickAt = now
    } else if (!hinted) {
      hinted = true
      ReaderSession.log("Couldn't find the way to receipts")
      Toast.makeText(this, "Open Account → Orders & Purchases → Warehouse", Toast.LENGTH_LONG)
        .show()
    }
  }

  /**
   * On the receipt list, newest first: opens the next receipt not read yet, skips gas station
   * receipts, turns to the next page of the list when needed, and stops at the first receipt
   * older than the 30-day window.
   */
  private fun readReceiptList(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    ReaderSession.step = "reading"
    // Kept so the app can show what it saw if no receipts are found.
    if (ReaderSession.pageCount() < DEBUG_PAGES) ReaderSession.addPage(lines)
    val cutoff = cutoffDate()
    val cards =
      lines
        .mapNotNull { l -> DATE_ANY.find(l.text)?.let { Card(l, it.value, cardType(l, lines)) } }
        .sortedBy { it.line.top }
    var newCards = 0
    for ((i, card) in cards.withIndex()) {
      // The date (to the minute) identifies a card; its label may be scrolled off.
      val key = card.date
      if (card.type != UNKNOWN) cardTypes[key] = card.type
      val type = cardTypes[key] ?: card.type
      if (listKeys.add(key)) newCards += 1
      if (key in doneReceipts) continue
      if (dayNumber(card.date) < cutoff) {
        finish()
        return
      }
      if (type == GAS) {
        doneReceipts.add(key)
        continue
      }
      val nextTop = cards.getOrNull(i + 1)?.line?.top ?: Int.MAX_VALUE
      // Below the bottom edge: scroll first.
      val button = viewReceiptButton(root, card.line.top, nextTop)
      if (button == null) {
        ReaderSession.log("Receipt ${card.date}: View Receipt not on screen yet")
        break
      }
      doneReceipts.add(key)
      val tries = (openTries[key] ?: 0) + 1
      openTries[key] = tries
      ReaderSession.startReceipt()
      receiptOpen = true
      receiptSeen.clear()
      receiptLines = 0
      receiptStale = 0
      // First a real tap on the screen; if that doesn't open it, the accessibility click.
      val tapped =
        if (tries == 1) tapCenter(button) || button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        else button.performAction(AccessibilityNodeInfo.ACTION_CLICK) || tapCenter(button)
      ReaderSession.log("Opening receipt ${card.date} (try $tries): ${if (tapped) "tapped" else "tap failed"}")
      if (tapped) {
        openingKey = key
        openingSince = now
        ReaderSession.progress(now)
        later(OPEN_RECEIPT_MS)
        return
      }
      ReaderSession.discardReceipt()
      receiptOpen = false
    }
    listStale = if (newCards == 0) listStale + 1 else 0
    ReaderSession.log(
      "Receipt list: ${cards.joinToString { "${it.date} ${it.type}" }.ifEmpty { "no dates on screen" }}"
    )
    // Up and down only: the Warehouse/Online tabs scroll sideways, and "forward" switches tab.
    val list = largestScrollable(root, verticalOnly = true)
    val scrolled =
      listStale < STALE_PAGES_TO_STOP &&
        list != null &&
        (swipeUp(list) ||
          (list.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id).also {
            if (it) afterScroll()
          }))
    if (scrolled) {
      ReaderSession.log("Scrolled the list")
      return
    }
    ReaderSession.log(if (list == null) "No scrollable list found" else "End of the list page")
    // End of this page of the list.
    if (nextListPage(root, lines, cards, cutoff)) return
    noteMoreReceipts(lines, cards, cutoff)
    finish()
  }

  private data class Card(val line: TextLine, val date: String, val type: String)

  /** "In-Warehouse" or "Gas Station", from the card's own text or the label above its date. */
  private fun cardType(date: TextLine, lines: List<TextLine>): String {
    fun typeOf(text: String) =
      when {
        GAS_LABEL.containsMatchIn(text) -> GAS
        WAREHOUSE_LABEL.containsMatchIn(text) -> WAREHOUSE
        else -> null
      }
    typeOf(date.text)?.let { return it }
    return lines
      .filter { l -> l.bottom <= date.top + 4 && date.top - l.top < CARD_LABEL_GAP }
      .maxByOrNull { it.top }
      ?.let { typeOf(it.text) }
      // Unknown: open it; a gas station receipt is recognized by its title and skipped.
      ?: UNKNOWN
  }

  /** The list shows 10 receipts a page: opens the next page if recent receipts may be on it. */
  private fun nextListPage(
    root: AccessibilityNodeInfo,
    lines: List<TextLine>,
    cards: List<Card>,
    cutoff: Int,
  ): Boolean {
    val showing = lines.firstNotNullOfOrNull { SHOWING.find(it.text) } ?: return false
    val shown = showing.groupValues[1].toIntOrNull() ?: return false
    val total = showing.groupValues[2].toIntOrNull() ?: return false
    val last = cards.lastOrNull() ?: return false
    if (shown >= total || dayNumber(last.date) < cutoff || listPagesTurned >= MAX_LIST_PAGES) {
      return false
    }
    val target =
      clickable(root, "Next")
        ?: clickableDescribed(root, NEXT_PAGE)
        ?: clickable(root, (shown / RECEIPTS_PER_PAGE + 1).toString())
        ?: return false
    if (!tapCenter(target) && !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false
    ReaderSession.log("Opened page ${listPagesTurned + 2} of the list")
    listPagesTurned += 1
    listStale = 0
    later(OPEN_RECEIPT_MS)
    return true
  }

  /** Says so if recent receipts may be on a page of the list that couldn't be opened. */
  private fun noteMoreReceipts(lines: List<TextLine>, cards: List<Card>, cutoff: Int) {
    val showing = lines.firstNotNullOfOrNull { SHOWING.find(it.text) } ?: return
    val shown = showing.groupValues[1].toIntOrNull() ?: return
    val total = showing.groupValues[2].toIntOrNull() ?: return
    val last = cards.lastOrNull() ?: return
    if (shown < total && dayNumber(last.date) >= cutoff) {
      ReaderSession.note = "Only the first $shown receipts in the Costco app were read."
    }
  }

  /** Reads an open receipt page by page inside its window, then closes it at the bottom. */
  private fun readReceipt(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    ReaderSession.step = "reading"
    if (!receiptOpen) {
      receiptScroll = null
      // A receipt that was already open when the reading started.
      ReaderSession.startReceipt()
      receiptOpen = true
      receiptSeen.clear()
      receiptLines = 0
      receiptStale = 0
    }
    val scroller = receiptScroller(root, lines) ?: receiptScroll?.takeIf { it.refresh() }
    if (scroller != null) receiptScroll = scroller
    val area = Rect()
    scroller?.getBoundsInScreen(area)
    // Every line in the window except the Costco app's own: positions can't be trusted here
    // (the window reports its title and text hundreds of pixels from where they're drawn), so
    // lines are told apart by their text. A filter by position read nothing at all.
    var hiddenRead = false
    var page =
      lines.filter { l ->
        !WINDOW_CHROME.matches(l.text) &&
          !HEADER.containsMatchIn(l.text) &&
          !TAB_BAR.matches(l.text) &&
          !LIST_CHROME.matches(l.text) &&
          !(CARD_DATE.matches(l.text))
      }
    if (page.size < MIN_RECEIPT_LINES) {
      // Nothing on screen as far as Android says: read the receipt's text where it is.
      val hidden = hiddenReceiptLines(root, receiptKey).filter { l ->
        !WINDOW_CHROME.matches(l.text) && !LIST_CHROME.matches(l.text) && !CARD_DATE.matches(l.text)
      }
      if (hidden.size > page.size) {
        ReaderSession.log("Read ${hidden.size} lines that Android reports out of sight")
        page = hidden
        hiddenRead = true
      }
    }
    if (lines.any { it.text.equals("Gas Station Receipt", ignoreCase = true) }) {
      // Opened from a card without a readable label: nothing to price-match here.
      ReaderSession.discardReceipt()
      receiptOpen = false
      closeWindow(root, lines)
      return
    }
    ReaderSession.addReceiptPage(page)
    receiptLines += page.size
    if (ReaderSession.receiptPageCount() == 1) {
      ReaderSession.log(
        if (scroller == null) "Receipt window has no scroll area"
        else "Receipt scroll area ${area.width()}x${area.height()} at ${area.left},${area.top}"
      )
    }
    val fresh = page.count { receiptSeen.add(it.text) }
    receiptStale = if (fresh == 0) receiptStale + 1 else 0
    val atBottom = page.any { ITEMS_SOLD.containsMatchIn(it.text) }
    if (
      atBottom ||
        hiddenRead ||
        receiptStale >= STALE_PAGES_TO_STOP ||
        ReaderSession.receiptPageCount() >= MAX_RECEIPT_PAGES ||
        scroller == null
    ) {
      closeReceipt(root, lines, now)
      return
    }
    // If a swipe didn't move it, try its own scroll-down action instead. Never "forward":
    // on a sideways pager that moves right, to another tab.
    // Short swipes: the receipt moves further than the finger, and a long swipe skipped lines.
    val swiped = receiptStale == 0 && swipe(scroller, up = true, RECEIPT_SWIPE_FROM, RECEIPT_SWIPE_TO)
    if (!swiped) {
      if (!scroller.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)) {
        ReaderSession.log("Receipt window won't scroll")
        closeReceipt(root, lines, now)
        return
      }
      afterScroll()
    }
  }

  private fun closeReceipt(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    ReaderSession.log("Read a receipt in ${ReaderSession.receiptPageCount()} pages, $receiptLines lines")
    receiptLines = 0
    ReaderSession.endReceipt()
    ReaderSession.progress(now)
    receiptOpen = false
    // Close on a later tick, after the last swipe has fully let go: a tap sent while a
    // gesture is still holding gets lost.
    closeTries = 0
    closingSince = now - CLOSE_WAIT_MS
    later(CLOSE_DELAY_MS)
  }

  /**
   * Closes the receipt window, a different way on each try: the X's accessibility click, a tap
   * on it, then a tap where the X should be. Scrolls back up to the X first if it's out of sight.
   */
  private fun closeWindow(root: AccessibilityNodeInfo, lines: List<TextLine>) {
    if (closingSince == 0L) closingSince = System.currentTimeMillis()
    val title = lines.firstOrNull { RECEIPT_TITLE.matches(it.text) }
    if (title == null && !hiddenCloseTried) {
      // The title and X are there but reported out of sight: their click still works.
      hiddenCloseTried = true
      val hidden = collect(root, visibleOnly = false).firstOrNull { RECEIPT_TITLE.matches(it.text) }
      val x = hidden?.let { closeX(root, it) }
      if (x != null && x.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        closeTries += 1
        ReaderSession.log("Closing the receipt window (try $closeTries, click on the X out of sight): sent")
        closingSince = System.currentTimeMillis()
        later(CLOSE_RECEIPT_MS)
        return
      }
    }
    if (title == null && scrollBacks < MAX_SCROLL_BACKS) {
      // At the bottom of the receipt the title and its X are scrolled away: go back up first.
      scrollBacks += 1
      if (scrollBacks == 1) ReaderSession.log("Scrolling back up to the receipt's X")
      val scroller = receiptScroll?.takeIf { it.refresh() } ?: largestScrollable(root, verticalOnly = true)
      // Ready to close as soon as the swipe has settled.
      closingSince = System.currentTimeMillis() - CLOSE_WAIT_MS
      if (scroller != null && swipe(scroller, up = false)) return
      if (scroller?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id) == true) {
        afterScroll()
        return
      }
      ReaderSession.log("Couldn't scroll back up to the X")
      scrollBacks = MAX_SCROLL_BACKS
    }
    closeTries += 1
    // The X on the title row; a "Close" button if there's no X.
    val close = title?.let { closeX(root, it) } ?: clickable(root, "Close")
    val bounds = Rect()
    close?.getBoundsInScreen(bounds)
    // Never Back: in the Costco app it switches to another tab instead of closing the receipt.
    val (done, how) =
      when {
        // Its accessibility click closes it; a tap on its reported position missed.
        closeTries == 1 && close != null ->
          close.performAction(AccessibilityNodeInfo.ACTION_CLICK) to "click"
        closeTries == 2 && close != null -> tapCenter(close) to "tap at ${bounds.centerX()},${bounds.centerY()}"
        title != null -> tapCloseXGuess(title)
        else -> false to "no X found"
      }
    ReaderSession.log("Closing the receipt window (try $closeTries, $how): ${if (done) "sent" else "failed"}")
    closingSince = System.currentTimeMillis()
    later(CLOSE_RECEIPT_MS)
  }

  /**
   * Taps where the X should be when it couldn't be found: the window is centered, so its right
   * edge is as far from the screen's right edge as the title is from the left.
   */
  private fun tapCloseXGuess(title: TextLine): Pair<Boolean, String> {
    val width = resources.displayMetrics.widthPixels
    val x = maxOf(width - title.left - CLOSE_X_INSET, title.right).coerceAtMost(width - 1).toFloat()
    val y = (title.top + title.bottom) / 2f
    return tapAt(x, y) to "tap at ${x.toInt()},${y.toInt()} (guess)"
  }

  /** A short tap on the middle of [node], like a finger. False if it couldn't be sent. */
  private fun tapCenter(node: AccessibilityNodeInfo): Boolean {
    val bounds = Rect()
    node.getBoundsInScreen(bounds)
    if (bounds.isEmpty) return false
    return tapAt(bounds.exactCenterX(), bounds.exactCenterY())
  }

  private fun tapAt(x: Float, y: Float): Boolean {
    val metrics = resources.displayMetrics
    if (x < 0 || y < 0 || x >= metrics.widthPixels || y >= metrics.heightPixels) return false
    val point = Path().apply {
      moveTo(x, y)
      lineTo(x, y)
    }
    val tap = GestureDescription.StrokeDescription(point, 0, TAP_MS)
    return dispatchGesture(GestureDescription.Builder().addStroke(tap).build(), null, handler)
  }

  /** Reads the next page as soon as the list stops changing, instead of a fixed wait. */
  private fun afterScroll() {
    val start = System.currentTimeMillis()
    fun check() {
      if (runId != ReaderSession.runId) return
      val now = System.currentTimeMillis()
      if (now - lastEventAt >= QUIET_MS || now - start >= MAX_SETTLE_MS) tick()
      else handler.postDelayed({ check() }, POLL_MS)
    }
    handler.postDelayed({ check() }, POLL_MS)
  }

  /**
   * Drags the list up by most of its height, then holds still so it doesn't fling. Schedules the
   * next tick when the gesture ends. False if the gesture couldn't be sent.
   */
  private fun swipeUp(list: AccessibilityNodeInfo): Boolean = swipe(list, up = true)

  /**
   * Like [swipeUp]; with [up] false it drags down, back toward the top. [far] and [near] are
   * where the drag starts and ends, as parts of the list's height.
   */
  private fun swipe(
    list: AccessibilityNodeInfo,
    up: Boolean,
    far: Float = SWIPE_FROM,
    near: Float = SWIPE_TO,
  ): Boolean {
    val bounds = Rect()
    list.getBoundsInScreen(bounds)
    // Only the part on screen: a scrolled area can reach above or below it, and a gesture
    // off the screen is refused with an error.
    val metrics = resources.displayMetrics
    bounds.top = bounds.top.coerceIn(0, metrics.heightPixels - 1)
    bounds.bottom = bounds.bottom.coerceIn(0, metrics.heightPixels - 1)
    if (bounds.height() < MIN_SWIPE_HEIGHT) return false
    // Right of the product photos, on the offer text; never off the screen.
    val screen = metrics.widthPixels
    val x = (bounds.left + bounds.width() * 0.7f).coerceIn(1f, screen - 2f)
    val from = bounds.top + bounds.height() * (if (up) far else near)
    val to = bounds.top + bounds.height() * (if (up) near else far)
    val drag = Path().apply {
      moveTo(x, from)
      lineTo(x, to)
    }
    val hold = Path().apply {
      moveTo(x, to)
      lineTo(x, to + 1f)
    }
    val dragStroke = GestureDescription.StrokeDescription(drag, 0, SWIPE_MS, true)
    val holdStroke = dragStroke.continueStroke(hold, 0, HOLD_MS, false)
    val gesture = GestureDescription.Builder().addStroke(dragStroke).build()
    val run = runId
    // Android sometimes never reports back on a gesture; then the reading sat still until the
    // screen was touched. Carry on after a while either way, but only once.
    var answered = false
    fun next(delayMs: Long) {
      if (answered || run != runId) return
      answered = true
      handler.postDelayed({ afterScroll() }, delayMs)
    }
    val sent =
      dispatchGesture(
        gesture,
        object : GestureResultCallback() {
          override fun onCompleted(description: GestureDescription?) {
            if (answered || run != runId) return
            val release = GestureDescription.Builder().addStroke(holdStroke).build()
            dispatchGesture(release, null, handler)
            next(HOLD_MS)
          }

          override fun onCancelled(description: GestureDescription?) {
            next(0)
          }
        },
        handler,
      )
    if (sent) {
      handler.postDelayed({
        if (!answered && run == runId) ReaderSession.log("A swipe got no answer; going on")
        next(0)
      }, SWIPE_MS + HOLD_MS + GESTURE_WATCHDOG_MS)
    }
    return sent
  }

  /** Taps Warehouse, then Warehouse Savings, the way the owner would. */
  private fun navigate(root: AccessibilityNodeInfo, lines: List<TextLine>, now: Long) {
    // The savings screen is open but its list is still loading.
    if (lines.any { VIEWED_ON.containsMatchIn(it.text) }) return
    if (now - lastClickAt < CLICK_GAP_MS) return
    val target =
      if (clicks < MAX_CLICKS) clickable(root, "Warehouse Savings") ?: clickable(root, "Warehouse")
      else null
    if (target != null && (tapCenter(target) || target.performAction(AccessibilityNodeInfo.ACTION_CLICK))) {
      clicks += 1
      lastClickAt = now
    } else if (!hinted) {
      hinted = true
      Toast.makeText(this, "Open Warehouse → Warehouse Savings", Toast.LENGTH_LONG).show()
    }
  }

  private fun finish() {
    ReaderSession.finish()
    stop()
  }

  private fun stop() {
    ticking = false
    handler.removeCallbacksAndMessages(null)
    overlay?.hide()
    val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    startActivity(intent)
  }

  private fun later(delayMs: Long) {
    handler.postDelayed({ tick() }, delayMs)
  }

  companion object {
    private const val FIRST_TICK_MS = 800L
    private const val TICK_MS = 900L
    private const val CLICK_GAP_MS = 2_000L
    private const val MAX_CLICKS = 6
    private const val MAX_PAGES = 400
    private const val STALE_PAGES_TO_STOP = 2
    // Drag from 88% to 18% of the list: 70% of a screen per step, 30% overlap.
    private const val SWIPE_FROM = 0.88f
    private const val SWIPE_TO = 0.18f
    private const val SWIPE_MS = 300L
    private const val HOLD_MS = 100L
    private const val GESTURE_WATCHDOG_MS = 2_500L
    // The list has settled when no change has been reported for this long.
    private const val QUIET_MS = 150L
    private const val MAX_SETTLE_MS = 1_000L
    private const val POLL_MS = 50L
    private const val MIN_SWIPE_HEIGHT = 200
    private const val MAX_SCROLL_BACKS = 15
    // Receipt pages: drag from 75% to 45% of the scroll area (the receipt moves further).
    private const val RECEIPT_SWIPE_FROM = 0.75f
    private const val RECEIPT_SWIPE_TO = 0.45f
    // Fewer lines than this on screen: read the receipt's text out of sight instead.
    private const val MIN_RECEIPT_LINES = 3
    private const val MAX_BOX_DEPTH = 12
    private const val MAX_CARD_DEPTH = 6
    // Recording: wait this long after a change before capturing; most screens per receipt.
    private const val RECORD_DELAY_MS = 250L
    private const val MAX_RECORD_PAGES = 400
    private const val OVERLAY_CHECK_MS = 500L
    // An order screen with fewer text lines than this is a transition, not worth keeping.
    private const val MIN_ORDER_LINES = 3
    private const val MAX_NODES = 3_000

    private const val MAX_RECEIPT_PAGES = 30
    private const val TAP_MS = 60L
    private const val OPEN_TIMEOUT_MS = 8_000L
    private const val MAX_OPEN_TRIES = 2
    private val WINDOW_CHROME =
      Regex("""^(in-warehouse receipt|gas station receipt|print receipt|close)$""", RegexOption.IGNORE_CASE)
    private const val CLOSE_WAIT_MS = 2_500L
    private const val CLOSE_DELAY_MS = 500L
    private const val LOST_BACK_MS = 6_000L
    private const val MAX_CLOSE_TRIES = 3
    // How far in from the window's right edge the X is.
    private const val CLOSE_X_INSET = 50
    // How big the X can be, and how far off the title's row its middle can be.
    private const val CLOSE_X_MAX = 260
    private const val OPEN_RECEIPT_MS = 1_200L
    private const val CLOSE_RECEIPT_MS = 900L
    // How far above a receipt's date its "In-Warehouse" / "Gas Station" label can be.
    private const val CARD_LABEL_GAP = 250
    // The price adjustment window is 30 days; one more day for time zones.
    private const val WINDOW_DAYS = 31
    private const val VIEW_RECEIPT = "View Receipt"
    private const val GAS = "gas"
    private const val WAREHOUSE = "warehouse"
    private const val UNKNOWN = "unknown"
    private const val RECEIPTS_PER_PAGE = 10
    private const val MAX_LIST_PAGES = 5
    private const val DEBUG_PAGES = 2
    private val GAS_LABEL = Regex("""gas\s*station""", RegexOption.IGNORE_CASE)
    private val WAREHOUSE_LABEL = Regex("""in[\s-]*warehouse""", RegexOption.IGNORE_CASE)
    private val NEXT_PAGE = Regex("""\bnext\b""", RegexOption.IGNORE_CASE)

    private val ITEM = Regex("""^item\s*#?\s*(\d{3,9})$""", RegexOption.IGNORE_CASE)
    private val RECEIPT_TITLE = Regex("""^(in-warehouse|gas station) receipt$""", RegexOption.IGNORE_CASE)
    // "11/21/2026 - 04:17pm", alone or inside a card's combined text.
    private val DATE_ANY =
      Regex(
        """(\d{1,2})/(\d{1,2})/(\d{4})\s*[-\u2013\u2014]?\s*\d{1,2}:\d{2}\s*[ap]\.?\s*m\.?""",
        RegexOption.IGNORE_CASE,
      )
    private val SHOWING =
      Regex("""showing\s+\d+\s*[-\u2013\u2014]\s*(\d+)\s+of\s+(\d+)""", RegexOption.IGNORE_CASE)
    // The Costco app's header above a receipt, and its bottom tab bar.
    private val HEADER = Regex("""^(orders\s*(&|and)\s*purchases|.*delivering to.*)$""", RegexOption.IGNORE_CASE)
    private val TAB_BAR = Regex("""^(explore|shop|account|warehouse|cart)$""", RegexOption.IGNORE_CASE)
    // The receipt list behind the window: card labels and buttons.
    private val LIST_CHROME =
      Regex(
        """^(back|search|back search|back to top|installation services|last \d+ months|your receipts will appear.*|change warehouse or delivery location|view receipt|in[\s-]*warehouse|gas\s*station|online|warehouse|showing\b.*|print receipt|orders and purchases)$""",
        RegexOption.IGNORE_CASE,
      )
    private val BARCODE_LINE = Regex("""21\d{18,22}""")
    private val RECEIPT_ROW =
      Regex(
        """^(\d{1,6}\.\d{2}-?(\s+[A-Z])?|[A-Z]?\s*\d{3,7}|subtotal|tax|\*+\s*total|amount:.*|visa|change)$""",
        RegexOption.IGNORE_CASE,
      )
    private val CARD_KEY =
      Regex("""(\d{1,2})/(\d{1,2})/(\d{4})\s*[-\u2013\u2014]?\s*(\d{1,2}):(\d{2})\s*([ap])""", RegexOption.IGNORE_CASE)
    // A card's date, "11/18/2026 - 06:01pm" (a receipt prints "11/18/2026 18:01 ...").
    private val CARD_DATE = Regex("""^\d{1,2}/\d{1,2}/\d{4}\s*[-\u2013]\s*\d{1,2}:\d{2}\s*[ap]m$""", RegexOption.IGNORE_CASE)
    // Lines only a receipt has (not the receipt list).
    private val RECEIPT_MARKER =
      Regex(
        """^(items\s*sold\s*:|whse\s*:|total number of items sold|instant savings|approved\s*-\s*purchase|please come again)""",
        RegexOption.IGNORE_CASE,
      )
    private val ITEMS_SOLD = Regex("""^items\s*sold\s*:""", RegexOption.IGNORE_CASE)

    /** "11/21/2026 - 04:17pm" as 20261121, for comparing dates. */
    private fun dayNumber(dateLine: String): Int {
      val m = DATE_ANY.find(dateLine) ?: return 0
      val (month, day, year) = m.destructured
      return year.toInt() * 10_000 + month.toInt() * 100 + day.toInt()
    }

    private fun cutoffDate(): Int {
      val c = Calendar.getInstance()
      c.add(Calendar.DAY_OF_YEAR, -WINDOW_DAYS)
      return c.get(Calendar.YEAR) * 10_000 + (c.get(Calendar.MONTH) + 1) * 100 +
        c.get(Calendar.DAY_OF_MONTH)
    }

    /** The "View Receipt" button of the card whose date line is at [top]. */
    private fun viewReceiptButton(
      root: AccessibilityNodeInfo,
      top: Int,
      nextTop: Int,
    ): AccessibilityNodeInfo? {
      val bounds = Rect()
      val node =
        nodesWithText(root, VIEW_RECEIPT)
          .filter { n ->
            n.getBoundsInScreen(bounds)
            // At or below the date (the whole card may be one element), above the next card.
            bounds.top >= top - 2 && bounds.top < nextTop
          }
          .minByOrNull { n ->
            n.getBoundsInScreen(bounds)
            bounds.top
          } ?: return null
      // Tapped at its position, so the text itself will do if no parent is marked tappable.
      return clickableSelfOrParent(node) ?: node
    }

    /**
     * The receipt's scrolling area: the smallest tall area under the title that scrolls up and
     * down. Not a sideways pager (its "scroll forward" switches tabs in the Costco app).
     */
    private fun receiptScroller(
      root: AccessibilityNodeInfo,
      lines: List<TextLine>,
    ): AccessibilityNodeInfo? {
      val title = lines.firstOrNull { RECEIPT_TITLE.matches(it.text) } ?: return null
      val x = (title.left + title.right) / 2
      var best: AccessibilityNodeInfo? = null
      var bestArea = Int.MAX_VALUE
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      val bounds = Rect()
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        if (!node.isScrollable || !node.isVisibleToUser || !scrollsVertically(node)) continue
        node.getBoundsInScreen(bounds)
        if (bounds.height() < MIN_SWIPE_HEIGHT || x !in bounds.left..bounds.right) continue
        val area = bounds.width() * bounds.height()
        if (area < bestArea) {
          best = node
          bestArea = area
        }
      }
      return best
    }

    /**
     * A receipt is open: its title is on screen, one of its bottom lines is, or the title is
     * still in the window but scrolled out of sight.
     */
    private fun receiptShowing(
      root: AccessibilityNodeInfo,
      lines: List<TextLine>,
      hiddenTitle: Boolean,
    ): Boolean =
      lines.any { RECEIPT_TITLE.matches(it.text) || RECEIPT_MARKER.containsMatchIn(it.text) } ||
        (hiddenTitle && hasTitleAnywhere(root))

    private fun hasTitleAnywhere(root: AccessibilityNodeInfo): Boolean {
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        val text = node.text?.toString()?.replace(Regex("\\s+"), " ")?.trim() ?: continue
        if (RECEIPT_TITLE.matches(text)) return true
      }
      return false
    }

    /**
     * The receipt's own date line for a card's [key] ("11/18/2026 - 06:00pm"): "11/18/2026 06:00"
     * at its bottom or "11/18/2026 18:00" next to the payment. Null for a key without a time.
     */
    private fun receiptDate(key: String): Regex? {
      val m = CARD_KEY.find(key) ?: return null
      val (month, day, year, hour, minute, half) = m.destructured
      val h12 = hour.toInt()
      val h24 = (h12 % 12) + if (half.startsWith("p", ignoreCase = true)) 12 else 0
      val date = "0?${month.toInt()}/0?${day.toInt()}/$year"
      return Regex("""(^|\s)$date\s*(0?$h12|$h24):$minute(\b|\d)""")
    }

    /** A receipt's text: every line but the Costco app's own (header, tabs, list, buttons). */
    private fun receiptText(lines: List<TextLine>): List<TextLine> =
      lines.filter { l ->
        !WINDOW_CHROME.matches(l.text) &&
          !HEADER.containsMatchIn(l.text) &&
          !TAB_BAR.matches(l.text) &&
          !LIST_CHROME.matches(l.text) &&
          // A card's "Total" label; the receipt prints "TOTAL".
          l.text != "Total" &&
          !CARD_DATE.matches(l.text)
      }

    /**
     * The text of every card in the receipt list (in sight or not): the smallest element around
     * each "View Receipt" that also holds the card's date, unless it holds a receipt too.
     */
    private fun cardLines(root: AccessibilityNodeInfo): Set<TextLine> {
      val out = mutableSetOf<TextLine>()
      for (button in nodesMatching(root) { it.equals(VIEW_RECEIPT, ignoreCase = true) }) {
        var box: AccessibilityNodeInfo? = button.parent
        var depth = 0
        while (box != null && depth < MAX_CARD_DEPTH) {
          val all = collect(box, visibleOnly = false)
          if (all.any { RECEIPT_TITLE.matches(it.text) || BARCODE_LINE.matches(it.text.replace(" ", "")) }) break
          if (all.any { DATE_ANY.containsMatchIn(it.text) }) {
            out.addAll(all)
            break
          }
          box = box.parent
          depth += 1
        }
      }
      return out
    }

    /** Rows like a receipt's: prices, item numbers, totals. */
    private fun looksLikeReceipt(lines: List<TextLine>): Boolean =
      lines.count { RECEIPT_ROW.containsMatchIn(it.text) } >= 2

    /** The receipt's barcode number ("21" and about 20 digits), which identifies it. */
    private fun barcodeOf(lines: List<TextLine>): String? =
      lines.firstNotNullOfOrNull { l -> BARCODE_LINE.matchEntire(l.text.replace(" ", ""))?.value }

    /**
     * Every line, in sight or not, of the smallest element around a receipt title that also
     * holds the receipt's barcode. Empty if there's none.
     */
    private fun hiddenReceiptBox(root: AccessibilityNodeInfo, barcode: String? = null): List<TextLine> {
      for (title in nodesMatching(root) { RECEIPT_TITLE.matches(it) }) {
        var box: AccessibilityNodeInfo? = title.parent
        var depth = 0
        while (box != null && depth < MAX_BOX_DEPTH) {
          val all = collect(box, visibleOnly = false)
          val found = barcodeOf(all)
          if (found != null && (barcode == null || found == barcode)) return all
          if (found != null) break
          box = box.parent
          depth += 1
        }
      }
      return emptyList()
    }

    /**
     * Every piece of text of the receipt with [barcode], in sight or not and with or without a
     * position, in layout order, as lines without positions (-1).
     */
    private fun receiptInOrder(root: AccessibilityNodeInfo, barcode: String): List<TextLine> {
      for (title in nodesMatching(root) { RECEIPT_TITLE.matches(it) }) {
        var box: AccessibilityNodeInfo? = title.parent
        var depth = 0
        while (box != null && depth < MAX_BOX_DEPTH) {
          val all = textInOrder(box)
          val found = barcodeOf(all)
          if (found == barcode) return all
          if (found != null) break
          box = box.parent
          depth += 1
        }
      }
      return emptyList()
    }

    /** Text under [root] in layout (depth-first) order, ignoring visibility and position. */
    private fun textInOrder(root: AccessibilityNodeInfo): List<TextLine> {
      val out = mutableListOf<TextLine>()
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        val text =
          node.text?.toString()
            ?: if (node.childCount == 0) node.contentDescription?.toString() else null
        val trimmed = text?.replace(Regex("\\s+"), " ")?.trim()
        if (trimmed.isNullOrEmpty()) continue
        out.add(TextLine(trimmed, -1, -1, -1, -1))
      }
      return out
    }

    /** Whether the receipt for [key] is in the window, in sight or not. */
    private fun hasReceiptDate(root: AccessibilityNodeInfo, key: String): Boolean {
      val date = receiptDate(key) ?: return false
      return collect(root, visibleOnly = false).any { date.containsMatchIn(it.text) }
    }

    /**
     * Every line of the receipt for [key], in sight or not: the text of the smallest element
     * around its date line that also holds the receipt's title.
     */
    private fun hiddenReceiptLines(root: AccessibilityNodeInfo, key: String): List<TextLine> {
      val date = receiptDate(key) ?: return emptyList()
      val dateNode = nodesMatching(root) { date.containsMatchIn(it) }.firstOrNull() ?: return emptyList()
      var box: AccessibilityNodeInfo? = dateNode.parent
      var depth = 0
      while (box != null && depth < MAX_BOX_DEPTH) {
        val all = collect(box, visibleOnly = false)
        if (all.any { RECEIPT_TITLE.matches(it.text) }) return all
        box = box.parent
        depth += 1
      }
      return emptyList()
    }

    /** Elements (in sight or not) whose own text matches [test]. */
    private fun nodesMatching(root: AccessibilityNodeInfo, test: (String) -> Boolean): List<AccessibilityNodeInfo> {
      val out = mutableListOf<AccessibilityNodeInfo>()
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        val text = node.text?.toString()?.replace(Regex("\\s+"), " ")?.trim() ?: continue
        if (test(text)) out.add(node)
      }
      return out
    }

    private fun hasAction(node: AccessibilityNodeInfo, id: Int) = node.actionList.any { it.id == id }

    /** Scrolls up and down: says so, or scrolls "forward" without offering left or right. */
    private fun scrollsVertically(node: AccessibilityNodeInfo): Boolean {
      val up = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
      val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
      val left = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
      val right = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
      if (hasAction(node, up) || hasAction(node, down)) return true
      if (hasAction(node, left) || hasAction(node, right)) return false
      return true
    }

    /**
     * The X on the receipt window's title row: the rightmost small element to the right of the
     * title whose middle is on the title's row (tappable if there is one).
     */
    private fun closeX(root: AccessibilityNodeInfo, title: TextLine): AccessibilityNodeInfo? {
      val row = (title.top + title.bottom) / 2
      val reach = maxOf(title.bottom - title.top, 40)
      val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        val b = Rect()
        node.getBoundsInScreen(b)
        if (b.isEmpty || b.left < title.right - 4) continue
        if (b.width() > CLOSE_X_MAX || b.height() > CLOSE_X_MAX) continue
        if (kotlin.math.abs(b.centerY() - row) > reach) continue
        candidates.add(node to b)
      }
      return candidates
        .sortedWith(compareByDescending<Pair<AccessibilityNodeInfo, Rect>> { it.first.isClickable }
          .thenByDescending { it.second.right })
        .firstOrNull()
        ?.first
    }

    /** The tappable element labelled [label] nearest the top of the screen. */
    private fun topmostClickable(root: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
      val bounds = Rect()
      return nodesWithText(root, label)
        .sortedBy { n ->
          n.getBoundsInScreen(bounds)
          bounds.top
        }
        .firstOrNull()
        ?.let { clickableSelfOrParent(it) ?: it }
    }

    /** A tappable element whose description matches [pattern], such as a "Next page" arrow. */
    private fun clickableDescribed(root: AccessibilityNodeInfo, pattern: Regex): AccessibilityNodeInfo? {
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        val description = node.contentDescription?.toString() ?: continue
        if (node.isVisibleToUser && pattern.containsMatchIn(description)) {
          clickableSelfOrParent(node)?.let { return it }
        }
      }
      return null
    }

    private fun clickableSelfOrParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
      var candidate: AccessibilityNodeInfo? = node
      var depth = 0
      while (candidate != null && depth <= 4) {
        if (candidate.isClickable && candidate.isEnabled) return candidate
        candidate = candidate.parent
        depth += 1
      }
      return null
    }
    private val VALID = Regex("""valid\s*through""", RegexOption.IGNORE_CASE)
    private val VIEWED_ON = Regex("""viewed\s*on""", RegexOption.IGNORE_CASE)

    private fun isSavingsList(lines: List<TextLine>): Boolean =
      lines.any { ITEM.matches(it.text) } && lines.any { VALID.containsMatchIn(it.text) }

    /** Every visible piece of text with its position on screen. */
    private fun collect(root: AccessibilityNodeInfo, visibleOnly: Boolean = true): List<TextLine> {
      val out = mutableListOf<TextLine>()
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      val bounds = Rect()
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        if (visibleOnly && !node.isVisibleToUser) continue
        // A container's description often repeats its children's text, so only leaves use it.
        val text =
          node.text?.toString()
            ?: if (node.childCount == 0) node.contentDescription?.toString() else null
        val trimmed = text?.replace(Regex("\\s+"), " ")?.trim()
        if (trimmed.isNullOrEmpty()) continue
        node.getBoundsInScreen(bounds)
        if (bounds.isEmpty) continue
        out.add(TextLine(trimmed, bounds.left, bounds.top, bounds.right, bounds.bottom))
      }
      return out
    }

    private fun largestScrollable(
      root: AccessibilityNodeInfo,
      verticalOnly: Boolean = false,
    ): AccessibilityNodeInfo? {
      var best: AccessibilityNodeInfo? = null
      var bestArea = 0
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      val bounds = Rect()
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        if (!node.isScrollable || !node.isVisibleToUser) continue
        if (verticalOnly && !scrollsVertically(node)) continue
        node.getBoundsInScreen(bounds)
        val area = bounds.width() * bounds.height()
        if (area > bestArea) {
          best = node
          bestArea = area
        }
      }
      return best
    }

    /**
     * The element labelled exactly [label] (its tappable parent if it has one). Elements are
     * tapped at their position, so plain text will do.
     */
    private fun clickable(root: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
      val nodes = nodesWithText(root, label)
      return nodes.firstNotNullOfOrNull { clickableSelfOrParent(it) } ?: nodes.firstOrNull()
    }

    /**
     * Visible elements whose own text or description is exactly [label]. Walks the tree like
     * [collect]: findAccessibilityNodeInfosByText misses the Costco app's text.
     */
    private fun nodesWithText(root: AccessibilityNodeInfo, label: String): List<AccessibilityNodeInfo> {
      val out = mutableListOf<AccessibilityNodeInfo>()
      val stack = ArrayDeque<AccessibilityNodeInfo>()
      stack.addLast(root)
      var visited = 0
      while (stack.isNotEmpty() && visited < MAX_NODES) {
        val node = stack.removeLast()
        visited += 1
        for (i in 0 until node.childCount) node.getChild(i)?.let { stack.addLast(it) }
        if (!node.isVisibleToUser) continue
        val text = (node.text ?: node.contentDescription)?.toString()?.replace(Regex("\\s+"), " ")?.trim()
        if (text.equals(label, ignoreCase = true)) out.add(node)
      }
      return out
    }
  }
}
