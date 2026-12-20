package com.kkh.shop_1.domain.item.service;

import com.kkh.shop_1.common.s3.S3Service;
import com.kkh.shop_1.domain.item.controller.ItemController;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.entity.ItemCategory;
import com.kkh.shop_1.domain.item.entity.ItemStatus;
import com.kkh.shop_1.domain.item.repository.ItemRepository;
import com.kkh.shop_1.domain.item.repository.ItemSearchRepository;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringJUnitConfig(ItemViewCountTest.TestConfig.class)
class ItemViewCountTest {

    private static final Long ITEM_ID = 1L;

    @Configuration
    @EnableCaching
    @Import({ItemService.class, ItemController.class})
    static class TestConfig {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }
    }

    @Autowired private ItemController itemController;
    @Autowired private ItemService itemService;
    @Autowired private CacheManager cacheManager;

    @MockBean private ItemRepository itemRepository;
    @MockBean private ItemSearchRepository itemSearchRepository;
    @MockBean private ItemSearchService itemSearchService;
    @MockBean private UserService userService;
    @MockBean private S3Service s3Service;
    @MockBean private RedisTemplate<String, Object> redisTemplate;

    private ZSetOperations<String, Object> zSet;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        cacheManager.getCache("item:detail").clear();
        zSet = mock(ZSetOperations.class);
        given(redisTemplate.opsForZSet()).willReturn(zSet);
    }

    @Test
    @DisplayName("상세 정보가 캐싱되어 있어도 볼 때마다 조회수와 랭킹이 집계된다")
    void everyView_isCounted_evenOnCacheHit() {
        Item item = Item.builder().name("상품").price(1000).quantity(5)
                .itemCategory(ItemCategory.ELECTRONICS).seller(mock(User.class)).status(ItemStatus.SELLING).build();
        ReflectionTestUtils.setField(item, "id", ITEM_ID);
        ReflectionTestUtils.setField(item, "createdAt", LocalDateTime.now());
        given(itemRepository.findById(ITEM_ID)).willReturn(Optional.of(item));

        for (int i = 0; i < 3; i++) {
            itemController.getItem(ITEM_ID);
        }

        verify(itemRepository, times(1)).findById(ITEM_ID); // 상세 캐시는 그대로 유지
        verify(zSet, times(3)).incrementScore("ranking:items:views", "1", 1.0);
        verify(zSet, times(3)).incrementScore("pending:items:views", "1", 1.0);
        verify(itemRepository, never()).increaseViewCount(anyLong(), anyInt()); // 조회 시점에는 DB 쓰기 없음
    }

    @Test
    @DisplayName("쌓인 조회수를 DB에 한 번에 반영하고 반영한 만큼만 차감한다")
    void flushViewCounts_appliesPendingViews() {
        given(zSet.rangeByScoreWithScores("pending:items:views", 1, Double.MAX_VALUE))
                .willReturn(Set.of(ZSetOperations.TypedTuple.of("1", 3.0)));

        itemService.flushViewCounts();

        verify(itemRepository).increaseViewCount(ITEM_ID, 3);
        verify(zSet).incrementScore("pending:items:views", "1", -3);
    }

    @Test
    @DisplayName("DB 반영에 실패하면 쌓인 조회수를 차감하지 않아 다음 주기에 다시 반영된다")
    void flushViewCounts_keepsPendingViews_onDbFailure() {
        given(zSet.rangeByScoreWithScores("pending:items:views", 1, Double.MAX_VALUE))
                .willReturn(Set.of(ZSetOperations.TypedTuple.of("1", 3.0)));
        willThrow(new IllegalStateException("DB 장애")).given(itemRepository).increaseViewCount(ITEM_ID, 3);

        assertThatThrownBy(() -> itemService.flushViewCounts()).isInstanceOf(IllegalStateException.class);

        verify(zSet, never()).incrementScore(any(), any(), anyDouble());
    }

    @Test
    @DisplayName("존재하지 않는 상품 조회는 랭킹에 집계하지 않는다")
    void missingItem_isNotRanked() {
        given(itemRepository.findById(999L)).willReturn(Optional.empty());

        assertThatThrownBy(() -> itemController.getItem(999L)).isInstanceOf(IllegalArgumentException.class);

        verify(zSet, never()).incrementScore(any(), any(), anyDouble());
    }
}
