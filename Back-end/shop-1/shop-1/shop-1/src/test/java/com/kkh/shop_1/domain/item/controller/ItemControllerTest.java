package com.kkh.shop_1.domain.item.controller;

import com.kkh.shop_1.ControllerTestSupport;
import com.kkh.shop_1.domain.item.dto.ItemDetailDTO;
import com.kkh.shop_1.domain.item.dto.ItemSummaryDTO;
import com.kkh.shop_1.domain.item.service.ItemSearchService;
import com.kkh.shop_1.domain.item.service.ItemService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultHandlers.print;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ItemController.class)
class ItemControllerTest extends ControllerTestSupport {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ItemService itemService;

    @MockBean
    private ItemSearchService itemSearchService;

    // -------------------------
    // 상품 전체 조회
    // -------------------------
    @Test
    @DisplayName("상품 전체 조회 성공")
    void getAllItems_success() throws Exception {
        // given
        ItemSummaryDTO dto = ItemSummaryDTO.builder()
                .id(1L)
                .name("테스트 상품")
                .price(10000)
                .thumbnailUrl("http://image.com/1.png")
                .status("SELLING")
                .build();

        given(itemService.searchItems(any(), any(Pageable.class))).willReturn(new PageImpl<>(List.of(dto)));

        // when & then
        mockMvc.perform(get("/items"))
                .andDo(print())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.content[0].id").value(1L))
                .andExpect(jsonPath("$.data.content[0].name").value("테스트 상품"))
                .andExpect(jsonPath("$.data.content[0].price").value(10000))
                .andExpect(jsonPath("$.data.content[0].thumbnailUrl").value("http://image.com/1.png"))
                .andExpect(jsonPath("$.data.content[0].status").value("SELLING"));
    }

    @Test
    @DisplayName("상품 전체 조회 - 빈 리스트")
    void getAllItems_emptyList_success() throws Exception {
        // given
        given(itemService.searchItems(any(), any(Pageable.class))).willReturn(new PageImpl<>(List.of()));

        // when & then
        mockMvc.perform(get("/items"))
                .andDo(print())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.content").isArray())
                .andExpect(jsonPath("$.data.content").isEmpty());
    }

    // -------------------------
    // 단건 조회 테스트
    // -------------------------
    @Test
    @DisplayName("상품 단건 조회 성공")
    void getItemById_success() throws Exception {
        // given: DTO 반환
        ItemDetailDTO dto = ItemDetailDTO.builder()
                .id(1L)
                .name("단건 상품")
                .price(5000)
                .quantity(10)
                .category("CLOTHING")
                .description("설명")
                .sellerNickname("판매자")
                .status("SELLING")
                .build();

        given(itemService.getItemDetail(1L)).willReturn(dto);

        // when & then
        mockMvc.perform(get("/items/1"))
                .andDo(print())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.id").value(1L))
                .andExpect(jsonPath("$.data.name").value("단건 상품"))
                .andExpect(jsonPath("$.data.price").value(5000))
                .andExpect(jsonPath("$.data.status").value("SELLING"));

        verify(itemService).recordView(1L);
    }

    @Test
    @DisplayName("상품 단건 조회 실패 - 존재하지 않음")
    void getItemById_fail() throws Exception {
        // given
        given(itemService.getItemDetail(1L))
                .willThrow(new IllegalArgumentException("아이템을 찾을 수 없습니다"));

        // when & then
        mockMvc.perform(get("/items/1"))
                .andDo(print())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("아이템을 찾을 수 없습니다"));

        verify(itemService, never()).recordView(any());
    }
}
