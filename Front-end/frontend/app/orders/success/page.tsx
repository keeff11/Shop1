"use client";

import { useEffect, useState, useRef, Suspense } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { fetchApi } from "@/lib/api";
import { toast } from "sonner";

// 토스는 orderId를 "ORDER_{주문}_{시각}"으로 돌려준다. 화면 이동에는 실제 주문 번호를 쓴다.
function toOrderNumber(rawOrderId: string): string {
  return rawOrderId.startsWith("ORDER_") ? rawOrderId.split("_")[1] : rawOrderId;
}

function OrderSuccessContent() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const [status, setStatus] = useState<"loading" | "success" | "pending" | "error">("loading");

  // 렌더링 주기에 영향을 받지 않는 Lock 변수 선언
  const processedRef = useRef(false);

  useEffect(() => {
    // 1. 이미 결제 승인 프로세스가 진행 중이라면 조기 종료 (중복 실행 방어)
    if (processedRef.current) return;

    const orderId = searchParams.get("orderId");          // 카카오·네이버: 주문 번호, 토스: ORDER_{주문}_{시각}
    const sessionId = searchParams.get("sessionId");      // 결제 시도 id (우리가 approvalUrl/successUrl에 넣은 값)
    const pgToken = searchParams.get("pg_token");         // 카카오
    const paymentKey = searchParams.get("paymentKey");    // 토스
    const amount = searchParams.get("amount");
    const paymentId = searchParams.get("paymentId");      // 네이버
    const resultCode = searchParams.get("resultCode");    // 네이버 (Success | Fail | UserCancel ...)

    // 네이버페이는 결제 실패/취소 시에도 returnUrl로 돌아온다. 승인 요청 없이 주문 상세로 보낸다.
    // (주문은 홀드 상태로 남아 있어 거기서 다시 결제할 수 있고, 시간이 지나면 만료 배치가 재고를 돌려놓는다)
    if (resultCode && resultCode !== "Success") {
      processedRef.current = true;
      toast.error(searchParams.get("resultMessage") || "결제가 취소되었거나 실패했습니다.");
      router.replace(orderId ? `/orders/detail/${toOrderNumber(orderId)}` : "/orders");
      return;
    }

    // 파라미터가 유효하지 않은 초기 렌더링 시에는 Lock을 걸지 않고 종료
    const pgCredential = pgToken || paymentKey || paymentId;
    if (!orderId || !sessionId || !pgCredential) {
      return;
    }

    // 2. API 호출 조건이 충족된 즉시 Lock 활성화
    processedRef.current = true;
    const orderNumber = toOrderNumber(orderId);

    const approvePayment = async () => {
      try {
        const params = new URLSearchParams({ orderId, sessionId });
        if (pgToken) params.set("pg_token", pgToken);
        if (paymentKey) {
          params.set("paymentKey", paymentKey);
          if (amount) params.set("amount", amount);
        }
        if (paymentId) params.set("paymentId", paymentId);

        // 백엔드 @Idempotent는 Idempotency-Key 헤더가 필수다.
        // 같은 결제 콜백(새로고침, 재시도)이면 항상 같은 키가 나오도록 PG가 준 값으로 결정적으로 만든다.
        const idempotencyKey = `approve:${orderId}:${pgCredential}`;

        const res = await fetchApi<{ data?: { orderId?: number; status?: string } }>(
          `/orders/payment/approve?${params.toString()}`,
          { credentials: "include", headers: { "Idempotency-Key": idempotencyKey } }
        );

        const detailPath = `/orders/detail/${res.data?.orderId ?? orderNumber}`;

        if (res.data?.status === "APPROVING") {
          // PG 응답을 확정하지 못했다(타임아웃 등). 결제 정합성 배치가 PG에 물어 1~2분 안에 확정한다.
          setStatus("pending");
          toast.info("결제 결과를 확인하고 있습니다. 잠시 후 주문 상세에서 확인해주세요.");
          router.replace(detailPath);
          return;
        }

        if (typeof window !== 'undefined') {
            window.dispatchEvent(new Event("cart-updated"));
            sessionStorage.removeItem("checkoutData");
        }

        setStatus("success");
        toast.success("결제가 정상적으로 완료되었습니다! 🎉");
        router.replace(detailPath);

      } catch (error: any) {
        console.error("결제 승인 실패:", error);
        setStatus("error");
        toast.error(error.message || "결제 승인 처리에 실패했습니다.");
        // 승인이 거절돼도 주문(홀드)은 남아 있으면 주문 상세에서 다시 결제할 수 있다.
        router.replace(`/orders/detail/${orderNumber}`);
      }
    };

    approvePayment();
  }, [searchParams, router]);

  return (
    <div className="min-h-screen flex flex-col items-center justify-center bg-gray-50">
      <div className="bg-white p-8 rounded-2xl shadow-lg border text-center max-w-sm w-full">
        {status === "loading" && (
          <>
            <div className="animate-spin rounded-full h-12 w-12 border-b-2 border-gray-900 mx-auto mb-4"></div>
            <h2 className="text-xl font-bold mb-2">결제 승인 중...</h2>
            <p className="text-gray-500 text-sm">잠시만 기다려주세요.</p>
          </>
        )}
        {status === "success" && <h2 className="text-xl font-bold text-blue-600">결제 완료!</h2>}
        {status === "pending" && <h2 className="text-xl font-bold text-amber-600">결제 확인 중</h2>}
        {status === "error" && <h2 className="text-xl font-bold text-red-600">결제 실패</h2>}
      </div>
    </div>
  );
}

export default function OrderSuccessPage() {
  return (
    <Suspense fallback={<div>Loading...</div>}>
      <OrderSuccessContent />
    </Suspense>
  );
}
