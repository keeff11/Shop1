package com.kkh.shop_1.domain.coupon.service;

import com.kkh.shop_1.domain.coupon.dto.CouponCreateRequest;
import com.kkh.shop_1.domain.coupon.dto.CouponResponse;
import com.kkh.shop_1.domain.coupon.entity.Coupon;
import com.kkh.shop_1.domain.coupon.entity.CouponType;
import com.kkh.shop_1.domain.coupon.entity.UserCoupon;
import com.kkh.shop_1.domain.coupon.repository.CouponRepository;
import com.kkh.shop_1.domain.coupon.repository.UserCouponRepository;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.service.ItemService;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.entity.UserRole;
import com.kkh.shop_1.domain.user.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional
public class CouponService {

    private final CouponRepository couponRepository;
    private final UserCouponRepository userCouponRepository;
    private final UserService userService;
    private final ItemService itemService;

    /**
     *
     * 쿠폰 생성
     *
     */
    public void createCoupon(Long userId, CouponCreateRequest req) {
        User user = userService.findById(userId);

        if (req.getCouponType() == CouponType.ALL || req.getCouponType() == CouponType.CATEGORY) {
            if (user.getUserRole() != UserRole.ADMIN) {
                throw new IllegalArgumentException("관리자만 생성할 수 있는 쿠폰입니다.");
            }
        }

        Item targetItem = null;

        if (req.getCouponType() == CouponType.TARGET) {
            if (user.getUserRole() != UserRole.SELLER) {
                throw new IllegalArgumentException("판매자만 타겟 쿠폰을 생성할 수 있습니다.");
            }

            targetItem = itemService.findById(req.getItemId())
                    .orElseThrow(() -> new IllegalArgumentException("상품이 존재하지 않습니다."));

            if (!targetItem.getSeller().getId().equals(userId)) {
                throw new IllegalArgumentException("본인 상품에만 쿠폰을 생성할 수 있습니다.");
            }
        }

        Coupon coupon = Coupon.builder()
                .name(req.getName())
                .discountType(req.getDiscountType())
                .discountValue(req.getDiscountValue())
                .couponType(req.getCouponType())
                .category(req.getCategory())
                .targetItem(targetItem)
                .createdBy(user) // 위에서 찾은 user
                .expiredAt(req.getExpiredAt())
                .totalQuantity(req.getTotalQuantity())
                .issuedQuantity(0)
                .build();

        couponRepository.save(coupon);

    }

    /**
     *
     * 내 쿠폰 조회
     *
     */
    @Transactional(readOnly = true)
    public List<CouponResponse> getMyCoupons(Long userId) {
        return userCouponRepository.findByUser_Id(userId)
                .stream()
                .map(uc -> new CouponResponse(
                        uc.getCoupon().getId(),
                        uc.getCoupon().getName(),
                        uc.getCoupon().getDiscountType(),
                        uc.getCoupon().getDiscountValue(),
                        uc.getCoupon().getCouponType(),
                        uc.getCoupon().getCategory(),
                        uc.getCoupon().getTargetItem() != null
                                ? uc.getCoupon().getTargetItem().getId()
                                : null,
                        uc.isUsed()
                ))
                .toList();
    }

    /**
     *
     * 단일 쿠폰 조회
     *
     */
    @Transactional(readOnly = true)
    public Coupon getCouponById(Long couponId) {
        return couponRepository.findById(couponId)
                .orElseThrow(() -> new RuntimeException("쿠폰을 찾을 수 없습니다. ID: " + couponId));
    }

    /**
     *
     * 주문 시 사용할 보유 쿠폰 조회 (소유 + 미사용 검증)
     *
     */
    @Transactional(readOnly = true)
    public UserCoupon getUsableUserCoupon(Long userId, Long couponId) {
        UserCoupon userCoupon = userCouponRepository.findByUser_IdAndCoupon_Id(userId, couponId)
                .orElseThrow(() -> new IllegalArgumentException("보유하지 않은 쿠폰입니다. ID: " + couponId));

        if (userCoupon.isUsed()) {
            throw new IllegalStateException("이미 사용된 쿠폰입니다. ID: " + couponId);
        }
        if (userCoupon.getReservedOrderId() != null) {
            throw new IllegalStateException("결제 대기 중인 다른 주문에서 사용 중인 쿠폰입니다. ID: " + couponId);
        }

        return userCoupon;
    }

    /**
     *
     * 주문(홀드) 생성 시 쿠폰 예약 (동시성 제어: 비관적 락). 같은 쿠폰을 두 주문이 동시에 잡지 못하게 한다.
     *
     */
    public void reserveUserCoupon(Long userCouponId, Long orderId) {
        UserCoupon userCoupon = userCouponRepository.findByIdWithPessimisticLock(userCouponId)
                .orElseThrow(() -> new IllegalArgumentException("보유 쿠폰을 찾을 수 없습니다. ID: " + userCouponId));

        userCoupon.reserve(orderId);
    }

    /**
     *
     * 홀드 만료 시 쿠폰 예약 해제. 이 주문이 잡고 있던 예약만 푼다.
     *
     */
    public void releaseUserCoupon(Long userCouponId, Long orderId) {
        userCouponRepository.findByIdWithPessimisticLock(userCouponId)
                .ifPresent(userCoupon -> userCoupon.release(orderId));
    }

    /**
     *
     * 주문 완료 시 보유 쿠폰 사용 처리 (동시성 제어: 비관적 락)
     *
     */
    public void markUserCouponUsed(Long userCouponId) {
        UserCoupon userCoupon = userCouponRepository.findByIdWithPessimisticLock(userCouponId)
                .orElseThrow(() -> new IllegalArgumentException("보유 쿠폰을 찾을 수 없습니다. ID: " + userCouponId));

        userCoupon.markUsed();
    }

    /**
     * 선착순 쿠폰 발급
     */
    public void issueCoupon(Long userId, Long couponId) {
        Coupon coupon = couponRepository.findByIdWithPessimisticLock(couponId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 쿠폰입니다."));

        if (userCouponRepository.existsByUser_IdAndCoupon_Id(userId, couponId)) {
            throw new IllegalStateException("이미 발급받은 쿠폰입니다.");
        }
        coupon.issue();

        User user = userService.findById(userId);
        UserCoupon userCoupon = UserCoupon.builder()
                .user(user)
                .coupon(coupon)
                .used(false)
                .build();

        userCouponRepository.save(userCoupon);
    }


}