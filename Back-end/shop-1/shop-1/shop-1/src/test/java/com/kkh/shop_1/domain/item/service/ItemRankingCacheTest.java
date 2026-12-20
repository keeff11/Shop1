package com.kkh.shop_1.domain.item.service;

import com.kkh.shop_1.common.s3.S3Service;
import com.kkh.shop_1.domain.item.dto.ItemSummaryDTO;
import com.kkh.shop_1.domain.item.dto.UpdateItemRequestDTO;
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

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringJUnitConfig(ItemRankingCacheTest.TestConfig.class)
class ItemRankingCacheTest {

    private static final String RANKING_KEY = "ranking:items:views";
    private static final Long ITEM_ID = 1L;
    private static final Long SELLER_ID = 10L;

    @Configuration
    @EnableCaching
    @Import(ItemService.class)
    static class TestConfig {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }
    }

    @Autowired private ItemService itemService;
    @Autowired private CacheManager cacheManager;

    @MockBean private ItemRepository itemRepository;
    @MockBean private ItemSearchRepository itemSearchRepository;
    @MockBean private UserService userService;
    @MockBean private S3Service s3Service;
    @MockBean private RedisTemplate<String, Object> redisTemplate;

    private ZSetOperations<String, Object> zSet;
    private Item item;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        cacheManager.getCache("items:ranking").clear();

        User seller = mock(User.class);
        given(seller.getId()).willReturn(SELLER_ID);
        item = Item.builder().name("인기상품").price(1000).quantity(5)
                .itemCategory(ItemCategory.ELECTRONICS).seller(seller).status(ItemStatus.SELLING).build();
        ReflectionTestUtils.setField(item, "id", ITEM_ID);

        zSet = mock(ZSetOperations.class);
        given(redisTemplate.opsForZSet()).willReturn(zSet);
        given(zSet.reverseRange(RANKING_KEY, 0, 9)).willReturn(Set.of("1"));
        given(itemRepository.findAllById(any())).willReturn(List.of(item));
        given(itemRepository.findById(ITEM_ID)).willReturn(Optional.of(item));
    }

    @Test
    @DisplayName("랭킹을 연속 조회하면 DB는 한 번만 조회한다")
    void ranking_isCached() {
        List<ItemSummaryDTO> first = itemService.getPopularItems();
        List<ItemSummaryDTO> second = itemService.getPopularItems();

        assertThat(first).extracting(ItemSummaryDTO::getId).containsExactly(ITEM_ID);
        assertThat(second).isEqualTo(first);
        verify(itemRepository, times(1)).findAllById(any());
    }

    @Test
    @DisplayName("집계된 상품이 없는 빈 랭킹은 캐싱하지 않는다")
    void emptyRanking_isNotCached() {
        given(zSet.reverseRange(RANKING_KEY, 0, 9)).willReturn(Set.of());
        assertThat(itemService.getPopularItems()).isEmpty();

        given(zSet.reverseRange(RANKING_KEY, 0, 9)).willReturn(Set.of("1"));
        assertThat(itemService.getPopularItems()).hasSize(1);
    }

    @Test
    @DisplayName("상품을 삭제하면 랭킹에서 즉시 사라진다")
    void deleteItem_evictsRanking() {
        assertThat(itemService.getPopularItems()).hasSize(1);

        itemService.deleteItem(ITEM_ID, SELLER_ID);

        assertThat(itemService.getPopularItems()).isEmpty();
    }

    @Test
    @DisplayName("상품을 수정하면 랭킹에 변경된 정보가 즉시 반영된다")
    void updateItem_evictsRanking() {
        itemService.getPopularItems();

        itemService.updateItem(ITEM_ID,
                new UpdateItemRequestDTO("변경상품", 2000, 5, "ELECTRONICS", "설명"), null, SELLER_ID);

        assertThat(itemService.getPopularItems()).extracting(ItemSummaryDTO::getName).containsExactly("변경상품");
    }

    @Test
    @DisplayName("자정 랭킹 초기화 시 랭킹 캐시도 비운다")
    void resetRanking_evictsRanking() {
        itemService.getPopularItems();

        itemService.resetItemRanking();

        itemService.getPopularItems();
        verify(itemRepository, times(2)).findAllById(any());
    }
}
