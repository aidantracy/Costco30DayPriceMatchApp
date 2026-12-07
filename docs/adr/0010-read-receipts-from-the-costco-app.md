# ADR 0010: Read warehouse receipts from the Costco app

**Status:** Accepted · **Date:** Nov 28, 2026 · **Builds on:** ADR 0006, ADR 0008

## Context

Purchases come from receipt screenshots (ADR 0006) or manual entry. Taking several overlapping screenshots per receipt is tedious, and the agreed build order ends with automatic receipt sync. The Costco app lists receipts under Account → Orders & Purchases → Warehouse, newest first, ten per page; each card has a type (In-Warehouse or Gas Station), date and time, and a View Receipt button that opens the full receipt in a scrollable window with a Close button. The receipt has no share or download option.

ADR 0008 already reads the Costco app through an accessibility service limited to its package.

## Decision

The same service gets a second mode, **receipts**. When the owner taps **Read receipts**:

1. The app opens the Costco app; the service taps Account → Orders & Purchases → the Warehouse tab.
2. Going down the list, it opens each **In-Warehouse** receipt dated within the last 31 days, reads it page by page inside the receipt window (swipes with overlap, as in ADR 0008), and closes it at "Items Sold". Gas Station receipts are skipped; it stops at the first older receipt.
3. Back in the app, each receipt goes through the existing screenshot parser (rows are rebuilt from the text positions). Receipts that add up are saved in one `POST /purchases/batch` with source `sync`; receipts already saved are counted as duplicates by the API. Ones that don't read cleanly are listed with the problem and a link to screenshot import.

## Consequences

- One tap instead of screenshots for every receipt; text comes from the app, not OCR.
- Only the first page of the list (ten receipts) is read. If recent receipts may be on the next page, the review says so.
- It depends on the Costco app's labels (Account, Orders & Purchases, Warehouse, View Receipt, Close, Items Sold) and layout; a redesign can break it, and screenshot import stays as the fallback.
- Receipt text (including card and membership details) stays on the phone; only parsed items and the receipt id are sent, as with screenshots.

## Update: record while the owner scrolls (mode `record`)

Phone testing showed the Costco app's receipt window is hard to drive: its reported text positions are offset from what's drawn, only a strip of the receipt is reported as visible, swipes move the receipt further than the finger (lines were skipped), short receipts are reported entirely out of sight, and the X closes only through its accessibility click.

The receipts screen now uses a third mode, **record**, instead. **Record receipts** opens the Costco app; the owner opens each receipt and scrolls to its bottom. The service taps and swipes nothing: a moment after each change in the Costco app it keeps the receipt text on screen (filtered by text, not position). A receipt starts when its title, bottom lines or barcode show, and ends when a receipt with another barcode shows. A receipt reported entirely out of sight is read from the element around its title that holds its barcode. Returning to the app (or **Done**) ends the recording; the review and saving are unchanged. The automatic `receipts` mode stays in the service but isn't offered.

While recording, the service draws a lime green border around the screen and a small draggable **Done** button (accessibility overlay windows, no extra permission; the border lets touches through). They show only while the Costco app is on screen. Tapping Done ends the recording, keeps what was recorded and returns to Price Match Tracker; the in-app Done button, the idle timeout (5 minutes) and the 20-minute limit still end it too.
