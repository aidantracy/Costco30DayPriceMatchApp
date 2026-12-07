# ADR 0011: Record online orders from the Costco app

Status: Accepted (first step)

## Context

Only warehouse purchases are price-checked today. Online orders are the other half of what the owner buys, and costco.com's order pages are harder to reach than the Costco app (sign-in, bot protection). The Costco app already lists online orders under Account → Orders & Purchases, and ADR 0010's record mode reads the Costco app while the owner opens and scrolls through it.

## Decision

Reuse record mode for online orders, in two steps:

1. **Mode `orders` (this ADR's first step).** The owner opens the Costco app's online orders and scrolls through them. The service keeps the text on each new screen, unfiltered and unparsed, with the same green border and Done button as receipt recording. The app shows the text (and can share it) so the layout of an order can be learned from real screens. Nothing is saved or sent to the server.
2. **A parser and saving**, once the layout is known: orders become purchases (source `sync`) like receipts do, so the daily price check covers them.

## Consequences

- No new permission and no new service; the accessibility service still reads only the Costco app and only while a recording runs.
- The recorded text can contain the owner's name, address and card details. It stays on the phone; the owner chooses whether to share it. Real order text is never copied into the repository: tests use invented data.
- It depends on the Costco app's order screens, like receipts do; screenshot import stays as the fallback.
