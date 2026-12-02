/**
 * Shared receipt renderer.
 *
 * Receipts are downloaded as standalone HTML files and opened from a blob URL,
 * so they inherit none of the app's protections. Building them by concatenating
 * server/user strings into a template meant any value (a learner name, a session
 * title, an order id) could inject markup — stored XSS in an admin's browser the
 * day a field stops being a plain id. Every dynamic value here goes through
 * `textContent`, so markup in a value is text, never HTML.
 */

const RECEIPT_STYLES = `
  body { font-family: 'Inter', -apple-system, sans-serif; max-width: 640px; margin: 40px auto; padding: 0 20px; color: #0f172a; }
  .receipt { border: 1px solid #e2e8f0; border-radius: 16px; padding: 32px; box-shadow: 0 8px 32px rgba(0,0,0,0.06); }
  .receipt__header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 24px; padding-bottom: 16px; border-bottom: 2px solid #f1f5f9; }
  .receipt__brand { font-size: 1.2rem; font-weight: 800; color: #0f766e; }
  .receipt__status { display: inline-flex; padding: 4px 10px; border-radius: 999px; font-size: 0.72rem; font-weight: 800; text-transform: uppercase; letter-spacing: 0.04em; }
  .receipt__title { font-size: 1.5rem; font-weight: 800; margin: 0 0 4px; }
  .receipt__sub { color: #64748b; font-size: 0.85rem; margin: 0 0 20px; }
  .receipt__grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-bottom: 20px; }
  .receipt__field { padding: 8px 0; }
  .receipt__field-label { font-size: 0.72rem; font-weight: 700; text-transform: uppercase; letter-spacing: 0.06em; color: #94a3b8; margin-bottom: 2px; }
  .receipt__field-value { font-size: 0.95rem; font-weight: 600; }
  .receipt__amount { text-align: center; padding: 20px; background: #f8fafc; border-radius: 12px; margin-bottom: 16px; }
  .receipt__amount-value { font-size: 2.2rem; font-weight: 900; color: #0f172a; }
  .receipt__amount-label { font-size: 0.78rem; color: #64748b; }
  .receipt__footer { text-align: center; font-size: 0.75rem; color: #94a3b8; margin-top: 24px; padding-top: 16px; border-top: 1px solid #e2e8f0; }
  .receipt__divider { height: 1px; background: #e2e8f0; margin: 16px 0; }
`;

export const RECEIPT_STATUS_COLORS = {
  RELEASED: "#059669",
  COMPLETED: "#059669",
  REFUNDED: "#7c3aed",
  ESCROWED: "#2563eb",
  FAILED: "#dc2626",
};

export function receiptStatusColor(status) {
  return RECEIPT_STATUS_COLORS[String(status || "").toUpperCase()] || "#92400e";
}

function element(doc, tagName, className, text) {
  const node = doc.createElement(tagName);
  if (className) {
    node.className = className;
  }
  if (text !== undefined && text !== null) {
    node.textContent = String(text);
  }
  return node;
}

/**
 * Renders a complete, self-contained HTML receipt document.
 *
 * @param {object} receipt
 * @param {string} receipt.heading        "Payment Receipt" / "Booking Receipt"
 * @param {string} [receipt.subtitle]     "Receipt #12 · 3 Mar 2026"
 * @param {string} [receipt.status]       status badge text
 * @param {string} [receipt.statusColor]  badge colour (whitelist via receiptStatusColor)
 * @param {string} [receipt.amount]       formatted amount
 * @param {string} [receipt.amountLabel]  label under the amount
 * @param {Array<{label: string, value: string}>} [receipt.fields]
 * @returns {string} serialisable HTML document
 */
export function buildReceiptHtml(receipt = {}) {
  const {
    heading = "Receipt",
    subtitle = "",
    status = "",
    statusColor = receiptStatusColor(status),
    amount = "",
    amountLabel = "Total Amount",
    fields = [],
  } = receipt;

  if (typeof document === "undefined") {
    return "";
  }

  const doc = document.implementation.createHTMLDocument(heading);

  const style = doc.createElement("style");
  style.textContent = RECEIPT_STYLES;
  doc.head.appendChild(style);

  const card = element(doc, "div", "receipt");

  const header = element(doc, "div", "receipt__header");
  header.appendChild(element(doc, "div", "receipt__brand", "Mentorly"));
  const badge = element(doc, "span", "receipt__status", status || "—");
  badge.style.color = statusColor;
  badge.style.backgroundColor = `${statusColor}15`;
  header.appendChild(badge);
  card.appendChild(header);

  card.appendChild(element(doc, "h1", "receipt__title", heading));
  if (subtitle) {
    card.appendChild(element(doc, "p", "receipt__sub", subtitle));
  }

  const amountBox = element(doc, "div", "receipt__amount");
  amountBox.appendChild(element(doc, "div", "receipt__amount-value", amount));
  amountBox.appendChild(element(doc, "div", "receipt__amount-label", amountLabel));
  card.appendChild(amountBox);

  const grid = element(doc, "div", "receipt__grid");
  fields.forEach(({ label, value }) => {
    const field = element(doc, "div", "receipt__field");
    field.appendChild(element(doc, "div", "receipt__field-label", label));
    field.appendChild(
      element(doc, "div", "receipt__field-value", value === "" || value == null ? "—" : value),
    );
    grid.appendChild(field);
  });
  card.appendChild(grid);

  card.appendChild(element(doc, "div", "receipt__divider"));

  const footer = element(doc, "div", "receipt__footer");
  footer.appendChild(
    element(doc, "div", null, `Mentorly Platform · Generated ${new Date().toLocaleString()}`),
  );
  footer.appendChild(element(doc, "div", null, "This is a computer-generated receipt."));
  card.appendChild(footer);

  doc.body.appendChild(card);

  return `<!DOCTYPE html>\n${doc.documentElement.outerHTML}`;
}
