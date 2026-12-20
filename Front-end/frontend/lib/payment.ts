// Front-end/frontend/lib/payment.ts
//
// 결제 세션을 열고 PG 결제창으로 보내는 공통 흐름.
// 주문(재고 홀드)은 이미 만들어져 있어야 한다. 결제창에서 이탈하거나 PG 준비가 실패해도 홀드는 남으므로,
// 같은 주문으로 이 함수를 다시 호출하면 된다(주문 상세 화면의 "다시 결제").

import { fetchApi } from "@/lib/api";
import { loadTossPayments } from "@tosspayments/payment-sdk";

export type PaymentType = "KAKAO_PAY" | "NAVER_PAY" | "TOSS_PAY";

interface ApiResponse<T> {
  success: boolean;
  message: string;
  data: T;
}

export interface PaymentSession {
  orderId: number;
  sessionId: number;
  paymentType: PaymentType;
  tid: string;
  redirectUrl?: string | null;
  amount: number;       // 서버가 확정한 결제 금액
  orderName: string;
  expiresAt: string;
}

const TOSS_CLIENT_KEY = process.env.NEXT_PUBLIC_TOSS_CLIENT_KEY;

export async function startPayment(orderId: number, paymentType: PaymentType): Promise<void> {
  if (paymentType === "TOSS_PAY" && !TOSS_CLIENT_KEY) {
    throw new Error("토스 클라이언트 키가 설정되지 않았습니다.");
  }

  const origin = window.location.origin;
  // 결제창에서 취소·실패하면 주문 상세로 돌아간다. 홀드가 남아 있어 거기서 다시 결제할 수 있다.
  const backToOrder = `${origin}/orders/detail/${orderId}`;

  const res = await fetchApi<ApiResponse<PaymentSession>>(`/orders/${orderId}/payments`, {
    method: "POST",
    credentials: "include",
    body: JSON.stringify({
      paymentType,
      // {orderId}, {sessionId}는 백엔드가 치환한다. 카카오(pg_token)·네이버(paymentId, resultCode)는
      // 이 URL 뒤에 자기 파라미터를 덧붙여 돌려보낸다.
      approvalUrl: `${origin}/orders/success?orderId={orderId}&sessionId={sessionId}`,
      cancelUrl: backToOrder,
      failUrl: backToOrder,
    }),
  });

  if (!res.success || !res.data) {
    throw new Error(res.message || "결제 준비에 실패했습니다.");
  }
  const session = res.data;

  if (paymentType === "KAKAO_PAY" || paymentType === "NAVER_PAY") {
    if (!session.redirectUrl) {
      throw new Error("결제 페이지 URL을 받지 못했습니다.");
    }
    window.location.href = session.redirectUrl;
    return;
  }

  const tossPayments = await loadTossPayments(TOSS_CLIENT_KEY!);
  await tossPayments.requestPayment("카드", {
    // 승인 단계에서 서버 금액과 비교하므로, 화면 계산값이 아니라 결제 세션이 확정한 금액으로 결제창을 연다.
    amount: session.amount,
    orderId: session.tid, // 백엔드가 만든 토스 주문번호 (ORDER_{주문}_{시각})
    orderName: session.orderName,
    customerName: "구매자",
    // 토스는 successUrl 뒤에 paymentKey, orderId(토스 주문번호), amount를 덧붙인다.
    successUrl: `${origin}/orders/success?sessionId=${session.sessionId}`,
    failUrl: backToOrder,
  });
}
