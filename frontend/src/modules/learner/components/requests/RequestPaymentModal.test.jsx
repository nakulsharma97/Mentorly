import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const mockGet = vi.fn();
const mockPost = vi.fn();

vi.mock("../../../../api/client", () => ({
  default: {
    get: (...args) => mockGet(...args),
    post: (...args) => mockPost(...args),
  },
}));

vi.mock("react-router", () => ({
  Link: ({ children, to, ...props }) => (
    <a href={to} {...props}>{children}</a>
  ),
}));

import RequestPaymentModal from "./RequestPaymentModal";

/**
 * The payment endpoint now returns a PaymentResponse whose checkout handoff
 * carries only what Razorpay needs; the modal must read that, not the old raw
 * gatewayResponse map.
 */
describe("RequestPaymentModal checkout handoff", () => {
  const razorpayCtor = vi.fn();

  beforeEach(() => {
    vi.stubEnv("VITE_RAZORPAY_KEY_ID", "rzp_test_live_key");
    mockGet.mockReset();
    mockPost.mockReset();
    razorpayCtor.mockReset();

    window.Razorpay = function Razorpay(options) {
      razorpayCtor(options);
      this.on = vi.fn();
      this.open = vi.fn();
    };

    mockGet.mockImplementation((url) => {
      if (url === "/api/v1/bookings") {
        return Promise.resolve({
          data: { data: { content: [{ id: 77, sessionId: 5 }] } },
        });
      }
      if (String(url).startsWith("/api/v1/sessions/")) {
        return Promise.resolve({ data: { data: { priceAmount: 500 } } });
      }
      return Promise.reject(new Error(`unexpected GET ${url}`));
    });

    mockPost.mockResolvedValue({
      data: {
        data: {
          id: 11,
          gateway: "razorpay",
          checkout: {
            gatewayOrderId: "order_ABC123",
            amountMinorUnits: 50000,
            currency: "INR",
            clientSecret: null,
          },
        },
      },
    });
  });

  afterEach(() => {
    vi.unstubAllEnvs();
    delete window.Razorpay;
  });

  const request = {
    id: 1,
    sessionId: 5,
    subject: "Backend Deep Dive",
    mentor: { id: 9, fullName: "Test Mentor" },
  };

  it("opens Razorpay with the checkout values from the payment DTO", async () => {
    render(<RequestPaymentModal request={request} onClose={() => {}} />);

    await userEvent.click(screen.getByRole("button", { name: /pay now/i }));

    await waitFor(() => expect(razorpayCtor).toHaveBeenCalledTimes(1));
    const options = razorpayCtor.mock.calls[0][0];
    expect(options.order_id).toBe("order_ABC123");
    expect(options.amount).toBe(50000);
    expect(options.currency).toBe("INR");
    expect(options.key).toBe("rzp_test_live_key");
  });

  it("shows an error instead of opening the widget when there is no handoff", async () => {
    mockPost.mockResolvedValue({
      data: { data: { id: 11, gateway: "razorpay", checkout: null } },
    });

    render(<RequestPaymentModal request={request} onClose={() => {}} />);

    await userEvent.click(screen.getByRole("button", { name: /pay now/i }));

    expect(
      await screen.findByText(/payment gateway not available/i),
    ).toBeInTheDocument();
    expect(razorpayCtor).not.toHaveBeenCalled();
  });
});
