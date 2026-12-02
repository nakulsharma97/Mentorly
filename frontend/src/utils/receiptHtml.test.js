import { describe, expect, it } from "vitest";
import { buildReceiptHtml, receiptStatusColor } from "./receiptHtml";

const HOSTILE = '<img src=x onerror="alert(1)">';

function parse(html) {
  return new DOMParser().parseFromString(html, "text/html");
}

describe("buildReceiptHtml", () => {
  it("renders the receipt fields as text", () => {
    const html = buildReceiptHtml({
      heading: "Payment Receipt",
      subtitle: "Receipt #12",
      status: "ESCROWED",
      amount: "₹1,200.00",
      fields: [
        { label: "Order ID", value: "ORDER_1" },
        { label: "Learner", value: "Asha Rao" },
      ],
    });

    const doc = parse(html);
    expect(doc.querySelector(".receipt__title").textContent).toBe("Payment Receipt");
    expect(doc.querySelector(".receipt__sub").textContent).toBe("Receipt #12");
    expect(doc.querySelector(".receipt__status").textContent).toBe("ESCROWED");
    const values = [...doc.querySelectorAll(".receipt__field-value")].map((n) => n.textContent);
    expect(values).toEqual(["ORDER_1", "Asha Rao"]);
  });

  it("never renders markup coming from a field value", () => {
    const html = buildReceiptHtml({
      heading: "Booking Receipt",
      status: "RELEASED",
      fields: [{ label: "Mentor", value: HOSTILE }],
      subtitle: HOSTILE,
    });

    const doc = parse(html);
    expect(doc.querySelector("img")).toBeNull();
    expect(doc.querySelectorAll("[onerror]")).toHaveLength(0);
    // The payload survives verbatim as text, which is the point.
    expect(doc.querySelector(".receipt__field-value").textContent).toBe(HOSTILE);
    expect(doc.querySelector(".receipt__sub").textContent).toBe(HOSTILE);
  });

  it("keeps a hostile status inside the badge instead of injecting attributes", () => {
    const html = buildReceiptHtml({
      heading: "Receipt",
      status: '" onmouseover="alert(1)',
    });

    const doc = parse(html);
    const badge = doc.querySelector(".receipt__status");
    expect(badge.textContent).toBe('" onmouseover="alert(1)');
    expect(badge.hasAttribute("onmouseover")).toBe(false);
  });

  it("falls back to the neutral status colour for unknown values", () => {
    expect(receiptStatusColor("ESCROWED")).toBe("#2563eb");
    expect(receiptStatusColor('<script>alert(1)</script>')).toBe("#92400e");
  });
});
