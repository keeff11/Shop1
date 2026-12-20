package com.kkh.shop_1.domain.item.service;

import com.kkh.shop_1.common.s3.S3Service;
import com.kkh.shop_1.common.util.ChosungUtils;
import com.kkh.shop_1.domain.item.document.ItemDocument;
import com.kkh.shop_1.domain.item.dto.*;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.entity.ItemCategory;
import com.kkh.shop_1.domain.item.entity.ItemImage;
import com.kkh.shop_1.domain.item.entity.ItemStatus;
import com.kkh.shop_1.domain.item.repository.ItemRepository;
import com.kkh.shop_1.domain.item.repository.ItemSearchRepository;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.UserService;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ItemService {

    private final ItemRepository itemRepository;
    private final ItemSearchRepository itemSearchRepository;
    private final UserService userService;
    private final S3Service s3Service;
    private final RedisTemplate<String, Object> redisTemplate;
    private static final String DEFAULT_IMAGE = "/no_image.jpg";
    private static final String RANKING_KEY = "ranking:items:views";
    private static final String PENDING_VIEWS_KEY = "pending:items:views";

    /**
     *
     * 상품 등록
     *
     */
    @Transactional
    @CacheEvict(value = "items", key = "'all'")
    public Long createItem(CreateItemRequestDTO createItemRequestDTO,
                           List<MultipartFile> images,
                           Long sellerId) {
        validatePriceAndQuantity(createItemRequestDTO.getPrice(), createItemRequestDTO.getQuantity());

        User seller = userService.findById(sellerId);
        Item item = convertToEntity(createItemRequestDTO, seller);

        item.setStatus(ItemStatus.SELLING);
        itemRepository.save(item);
        processItemImages(item, images);
        syncToSearchIndexAfterCommit(item);

        return item.getId();
    }

    /**
     *
     * 상품 수정
     *
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "items", key = "'all'"),       // 목록 캐시 삭제
            @CacheEvict(value = "items:ranking", key = "'top10'"), // 랭킹 캐시 삭제
            @CacheEvict(value = "item:detail", key = "#itemId") // 상세 캐시 삭제
    })
    public Long updateItem(Long itemId, UpdateItemRequestDTO request, List<MultipartFile> newImages, Long sellerId) {
        validatePriceAndQuantity(request.getPrice(), request.getQuantity());

        Item item = itemRepository.findById(itemId)
                .orElseThrow(() -> new EntityNotFoundException("상품을 찾을 수 없습니다."));

        if (!item.getSeller().getId().equals(sellerId)) {
            log.warn("[SECURITY] Unauthorized update attempt: ItemID={}, UserID={}", itemId, sellerId);
            throw new AccessDeniedException("수정 권한이 없습니다.");
        }

        item.update(
                request.getName(),
                request.getPrice(),
                request.getQuantity(),
                parseCategory(request.getCategory()),
                request.getDescription()
        );

        if (newImages != null && !newImages.isEmpty()) {
            if (item.getThumbnailUrl() != null && !item.getThumbnailUrl().equals(DEFAULT_IMAGE)) {
                s3Service.deleteImageByUrl(item.getThumbnailUrl());
            }
            item.getImages().forEach(img -> s3Service.deleteImageByUrl(img.getImageUrl()));

            item.clearImages();
            processItemImages(item, newImages);
        }

        syncToSearchIndexAfterCommit(item);
        return item.getId();
    }

    /**
     *
     * 상품 삭제
     *
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "items", key = "'all'"),
            @CacheEvict(value = "items:ranking", key = "'top10'"),
            @CacheEvict(value = "item:detail", key = "#itemId")
    })
    public void deleteItem(Long itemId, Long currentUserId) {
        Item item = itemRepository.findById(itemId)
                .orElseThrow(() -> new EntityNotFoundException("해당 상품을 찾을 수 없습니다."));

        if (!item.getSeller().getId().equals(currentUserId)) {
            throw new AccessDeniedException("본인이 등록한 상품만 삭제할 수 있습니다.");
        }

        item.setStatus(ItemStatus.DELETED);
        log.info("상품 논리 삭제 완료 (ID: {})", itemId);
        removeFromSearchIndexAfterCommit(itemId);
    }

    /**
     *
     * 조회수 및 실시간 랭킹 집계
     * - 상세 조회 캐시에 적중해도 집계되도록 getItemDetail과 분리
     * - 인기 상품의 DB 행 잠금 경합을 피하기 위해 Redis에만 기록하고, DB에는 flushViewCounts가 모아서 반영
     *
     */
    public void recordView(Long itemId) {
        String member = String.valueOf(itemId);
        redisTemplate.opsForZSet().incrementScore(RANKING_KEY, member, 1.0);
        redisTemplate.opsForZSet().incrementScore(PENDING_VIEWS_KEY, member, 1.0);
    }

    /**
     *
     * Redis에 쌓인 조회수를 1분마다 DB에 반영
     * - 반영한 만큼만 차감하므로, 반영 도중 들어온 조회수는 다음 주기에 처리됨
     *
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void flushViewCounts() {
        Set<ZSetOperations.TypedTuple<Object>> pending =
                redisTemplate.opsForZSet().rangeByScoreWithScores(PENDING_VIEWS_KEY, 1, Double.MAX_VALUE);
        if (pending == null) return;

        for (ZSetOperations.TypedTuple<Object> view : pending) {
            int count = view.getScore().intValue();
            itemRepository.increaseViewCount(Long.parseLong(view.getValue().toString()), count);
            redisTemplate.opsForZSet().incrementScore(PENDING_VIEWS_KEY, view.getValue(), -count);
        }
    }

    /**
     *
     * 상품 상세 조회
     *
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "item:detail", key = "#itemId")
    public ItemDetailDTO getItemDetail(Long itemId) {

        Item item = itemRepository.findById(itemId)
                .orElseThrow(() -> new IllegalArgumentException("상품이 존재하지 않습니다. ID: " + itemId));

        if (item.getStatus() == ItemStatus.DELETED) {
            throw new EntityNotFoundException("삭제된 상품입니다.");
        }

        return ItemDetailDTO.from(item);
    }

    /**
     *
     * 재고 차감
     *
     */
    @CacheEvict(value = "item:detail", key = "#itemId")
    public void decreaseStock(Long itemId, int quantity) {
        int updatedRows = itemRepository.decreaseStock(itemId, quantity);
        if (updatedRows == 0) {
            throw new IllegalStateException("재고가 부족합니다. ItemID: " + itemId);
        }
    }

    /**
     *
     * 재고 복구
     *
     */
    @CacheEvict(value = "item:detail", key = "#itemId")
    public void increaseStock(Long itemId, int quantity) {
        itemRepository.increaseStock(itemId, quantity);
    }

    // --- 조회용 (ReadOnly) ---

    @Transactional(readOnly = true)
    public List<ItemSummaryDTO> getMyItems(Long sellerId) {
        return itemRepository.findBySellerIdOrderByCreatedAtDesc(sellerId).stream()
                .filter(item -> item.getStatus() != ItemStatus.DELETED)
                .map(ItemSummaryDTO::from)
                .toList();
    }

    // 전체 목록 조회
    @Transactional(readOnly = true)
    public Page<ItemSummaryDTO> searchItems(ItemSearchCondition condition, Pageable pageable) {
        return itemRepository.search(condition, pageable)
                .map(ItemSummaryDTO::from);
    }

    // 전체 목록 조회 (캐시 적용 유지)
    @Transactional(readOnly = true)
    @Cacheable(value = "items", key = "'all'")
    public List<ItemSummaryDTO> getAllItems() {
        return itemRepository.findAllWithImages().stream()
                .filter(item -> item.getStatus() != ItemStatus.DELETED)
                .map(ItemSummaryDTO::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ItemSummaryDTO> getItemsByCategory(String categoryName) {
        ItemCategory category = parseCategory(categoryName);
        return itemRepository.findByItemCategory(category).stream()
                .filter(item -> item.getStatus() != ItemStatus.DELETED)
                .map(ItemSummaryDTO::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public Optional<Item> findById(Long itemId) {
        return itemRepository.findById(itemId);
    }

    // --- Private Helper Methods ---

    private void processItemImages(Item item, List<MultipartFile> images) {
        if (images == null || images.isEmpty()) {
            item.setThumbnailUrl(DEFAULT_IMAGE);
            return;
        }

        String folderPath = "items/" + item.getId();

        for (int i = 0; i < images.size(); i++) {
            try {
                String imageUrl = s3Service.uploadImage(folderPath, images.get(i));

                ItemImage itemImage = ItemImage.builder()
                        .imageUrl(imageUrl)
                        .sortOrder(i)
                        .build();
                item.addImage(itemImage);

                if (i == 0) {
                    item.setThumbnailUrl(imageUrl);
                }
            } catch (IOException e) {
                log.error("S3 Image upload failed. ItemID: {}", item.getId(), e);
                throw new RuntimeException("S3 Image upload failed.", e);
            }
        }
    }

    private void validatePriceAndQuantity(int price, int quantity) {
        if (price <= 0) {
            throw new IllegalArgumentException("상품 가격은 0원보다 커야 합니다.");
        }
        if (quantity < 0) {
            throw new IllegalArgumentException("상품 수량은 0개 이상이어야 합니다.");
        }
    }

    /**
     *
     * 트랜잭션 커밋 후 Elasticsearch 색인을 갱신한다. (롤백 시 색인에 반영되지 않도록 커밋 이후로 지연)
     *
     */
    private void syncToSearchIndexAfterCommit(Item item) {
        Long itemId = item.getId();
        String name = item.getName();
        runAfterCommit(() -> {
            try {
                itemSearchRepository.save(ItemDocument.from(item, ChosungUtils.extract(name)));
            } catch (Exception e) {
                log.error("Elasticsearch 색인 동기화 실패. ItemID: {}", itemId, e);
            }
        });
    }

    private void removeFromSearchIndexAfterCommit(Long itemId) {
        runAfterCommit(() -> {
            try {
                itemSearchRepository.deleteById(itemId);
            } catch (Exception e) {
                log.error("Elasticsearch 색인 삭제 실패. ItemID: {}", itemId, e);
            }
        });
    }

    private void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private Item convertToEntity(CreateItemRequestDTO request, User seller) {
        return Item.builder()
                .name(request.getName())
                .price(request.getPrice())
                .quantity(request.getQuantity())
                .itemCategory(parseCategory(request.getCategory()))
                .description(request.getDescription())
                .seller(seller)
                .status(ItemStatus.SELLING)
                .build();
    }

    private ItemCategory parseCategory(String categoryName) {
        try {
            return ItemCategory.valueOf(categoryName.toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("존재하지 않는 카테고리입니다: " + categoryName);
        }
    }

    // 실시간 인기 상품 Top 10 조회 (60초 캐시, 집계 전 빈 결과는 캐싱하지 않음)
    @Transactional(readOnly = true)
    @Cacheable(value = "items:ranking", key = "'top10'", unless = "#result.isEmpty()")
    public List<ItemSummaryDTO> getPopularItems() {
        Set<Object> topItemIds = redisTemplate.opsForZSet().reverseRange(RANKING_KEY, 0, 9);

        if (topItemIds == null || topItemIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> itemIds = topItemIds.stream()
                .map(id -> Long.parseLong(id.toString().replace("\"", "")))
                .toList();

        List<Item> items = itemRepository.findAllById(itemIds);

        Map<Long, Item> itemMap = items.stream()
                .collect(Collectors.toMap(Item::getId, item -> item));

        return itemIds.stream()
                .map(itemMap::get)
                .filter(item -> item != null && item.getStatus() != ItemStatus.DELETED)
                .map(ItemSummaryDTO::from)
                .toList();
    }

    @Scheduled(cron = "0 0 0 * * *")
    @CacheEvict(value = "items:ranking", key = "'top10'")
    public void resetItemRanking() {
        redisTemplate.delete(RANKING_KEY);
        log.info("실시간 인기 상품 Redis 랭킹 데이터가 초기화되었습니다.");
    }

    public void addRecentItem(String viewerId, Long itemId) {
        String key = "recent:items:" + viewerId;
        long timestamp = System.currentTimeMillis();

        redisTemplate.opsForZSet().add(key, String.valueOf(itemId), timestamp);

        Long size = redisTemplate.opsForZSet().zCard(key);
        if (size != null && size > 10) {
            redisTemplate.opsForZSet().removeRange(key, 0, size - 11);
        }

        redisTemplate.expire(key, Duration.ofDays(7));
    }

    @Transactional(readOnly = true)
    public List<ItemSummaryDTO> getRecentItems(String viewerId) {
        String key = "recent:items:" + viewerId;

        Set<Object> itemIds = redisTemplate.opsForZSet().reverseRange(key, 0, 9);

        if (itemIds == null || itemIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> ids = itemIds.stream()
                .map(id -> Long.parseLong(id.toString().replace("\"", "")))
                .toList();

        List<Item> items = itemRepository.findAllById(ids);
        Map<Long, Item> itemMap = items.stream().collect(Collectors.toMap(Item::getId, i -> i));

        return ids.stream()
                .map(itemMap::get)
                .filter(item -> item != null && item.getStatus() != ItemStatus.DELETED)
                .map(ItemSummaryDTO::from)
                .toList();
    }
}