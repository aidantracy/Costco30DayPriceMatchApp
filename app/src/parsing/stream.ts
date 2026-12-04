/**
 * Rows of a receipt from its text in layout order, with no positions: the Costco app gives
 * some receipt text no position on screen, but its order is still top to bottom, left to right.
 * A row ends at its price (and the tax flag after it), and a new row starts at a line every
 * receipt prints on its own (SUBTOTAL, TAX, the footer and so on).
 */
export function rowsInOrder(texts: string[]): string[] {
  const rows: string[] = [];
  let row: string[] = [];
  const end = () => {
    if (row.length) rows.push(row.join(' '));
    row = [];
  };
  for (let i = 0; i < texts.length; i++) {
    const text = texts[i].replace(/\s+/g, ' ').trim();
    if (!text) continue;
    // "****" then "TOTAL" stay one row, and so do labels read before their amounts
    // ("SUBTOTAL", "TAX", "34.47", "2.07"); the parser pairs them up.
    const labelsOnly = row.length > 0 && row.every((w) => /^(\*+|SUBTOTAL|TAX)$/.test(w));
    if (STARTS_ROW.test(text) && !labelsOnly) end();
    row.push(text);
    const labels = row.filter((w) => /^(SUBTOTAL|TAX)$/.test(w)).length;
    const amounts = row.length - labels - row.filter((w) => /^\*+$/.test(w)).length;
    if (PRICE.test(text) && (labels < 2 || amounts >= labels)) {
      // The tax flag printed under the price: "Y" or "N".
      if (!/\s[A-Z]$/.test(text) && TAX_FLAG.test(texts[i + 1]?.trim() ?? ''))
        row.push(texts[++i].trim());
      end();
    } else if (WHOLE_ROW.test(text)) {
      end();
    }
  }
  end();
  return rows;
}

// Ends in a price, with or without "$", a trailing "-" (a discount) or its tax flag.
const PRICE = /(^|\s)-?\$?\d{1,6}\.\d{2}-?(\s+[A-Z])?$/;
const TAX_FLAG = /^[YN]$/;
// Lines that always begin a row of their own.
const STARTS_ROW =
  /^(SUBTOTAL|TAX\b|TOTAL\b|\*+$|INSTANT SAVINGS|APPROVED\b|AMOUNT:|VISA\b|MASTERCARD\b|DEBIT\b|CHANGE\b|X{4,}|\(A\)|Thank You|Please Come Again|Whse:|Items Sold|P\d+\s+\d|\d{1,2}\/\d{1,2}\/\d{4}|21\d{21}$)/i;
// Lines that are a whole row by themselves.
const WHOLE_ROW =
  /^(21\d{21}|TOTAL NUMBER OF ITEMS SOLD\s*=\s*\d+|Items Sold:?\s*\d+|APPROVED\b.*|AMOUNT:.*\d|Thank You!?|Please Come Again|P\d+\s+\d.*)$/i;
