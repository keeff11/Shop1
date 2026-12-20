package com.kkh.shop_1.domain.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.entity.ItemCategory;
import com.kkh.shop_1.domain.item.entity.ItemStatus;
import com.kkh.shop_1.domain.item.repository.ItemRepository;
import com.kkh.shop_1.domain.item.repository.ItemSearchRepository;
import com.kkh.shop_1.domain.item.service.ItemSearchService;
import com.kkh.shop_1.domain.order.dto.PaymentApproveResponseDTO;
import com.kkh.shop_1.domain.order.dto.PaymentReadyResponseDTO;
import com.kkh.shop_1.domain.order.service.PaymentService;
import com.kkh.shop_1.domain.order.service.PaymentServiceFactory;
import com.kkh.shop_1.domain.outbox.service.OutboxEventPublisher;
import com.kkh.shop_1.domain.user.entity.LoginType;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.entity.UserRole;
import com.kkh.shop_1.domain.user.repository.UserRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 *
 * 락 대기와 PG 호출 중에는 DB 커넥션을 쥐고 있지 않아야 한다.
 * open-in-view가 켜져 있으면 트랜잭션이 끝나도 요청이 끝날 때까지 커넥션이 반납되지 않으므로,
 * 실제 HTTP 요청 경로(MockMvc)로 주문 → 결제 세션 → 승인을 거치며 사용 중인 커넥션 수를 확인한다.
 *
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class OrderConnectionUsageTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private DataSource dataSource;
    @Autowired private UserRepository userRepository;
    @Autowired private ItemRepository itemRepository;

    @SpyBean private RedissonClient redissonClient;
    @MockBean private PaymentServiceFactory paymentServiceFactory;
    @MockBean private OutboxEventPublisher outboxEventPublisher;
    @MockBean private ItemSearchRepository itemSearchRepository;
    @MockBean private ItemSearchService itemSearchService;

    @Test
    @DisplayName("새 배송지로 주문부터 승인까지 진행하는 동안, 락 대기와 PG 호출 중에는 커넥션을 쥐지 않는다")
    void doesNotHoldConnectionWhileWaiting() throws Exception {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        User user = userRepository.save(User.builder()
                .loginType(LoginType.LOCAL).email(unique + "@test.com").password("1234")
                .nickname("회원_" + unique).userRole(UserRole.SELLER).build());
        Item item = itemRepository.save(Item.builder()
                .name("상품_" + unique).price(1000).quantity(10).itemCategory(ItemCategory.OTHERS)
                .status(ItemStatus.SELLING).seller(user).build());

        AtomicInteger duringLock = new AtomicInteger(-1);
        AtomicInteger duringReady = new AtomicInteger(-1);
        AtomicInteger duringApprove = new AtomicInteger(-1);

        RLock multiLock = mock(RLock.class);
        given(multiLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).willAnswer(invocation -> {
            duringLock.set(heldConnections());
            return true;
        });
        doReturn(multiLock).when(redissonClient).getMultiLock(any(RLock[].class));

        PaymentService paymentService = mock(PaymentService.class);
        given(paymentServiceFactory.getService(any())).willReturn(paymentService);
        given(paymentService.ready(any())).willAnswer(invocation -> {
            duringReady.set(heldConnections());
            return PaymentReadyResponseDTO.builder().tid("TID_" + unique).redirectUrl("http://localhost/pay").build();
        });
        given(paymentService.approve(any())).willAnswer(invocation -> {
            duringApprove.set(heldConnections());
            return mock(PaymentApproveResponseDTO.class);
        });

        // ① 홀드. addressId 없이 새 배송지를 입력하는 경로
        JsonNode order = call(user, post("/orders/create").contentType(MediaType.APPLICATION_JSON).content("""
                {"paymentType":"KAKAO_PAY","itemOrders":[{"itemId":%d,"quantity":2}],
                 "zipCode":"12345","roadAddress":"도로명","detailAddress":"101호",
                 "recipientName":"받는이","recipientPhone":"010-0000-0000"}""".formatted(item.getId())));
        long orderId = order.get("orderId").asLong();

        // ② 결제 세션
        JsonNode session = call(user, post("/orders/{id}/payments", orderId).contentType(MediaType.APPLICATION_JSON).content("""
                {"paymentType":"KAKAO_PAY","approvalUrl":"http://localhost/ok",
                 "cancelUrl":"http://localhost/cancel","failUrl":"http://localhost/fail"}"""));

        // ③ 승인
        JsonNode approved = call(user, get("/orders/payment/approve")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .param("orderId", String.valueOf(orderId))
                .param("sessionId", session.get("sessionId").asText())
                .param("pg_token", "token"));

        assertThat(approved.get("status").asText()).isEqualTo("PAID");
        assertThat(approved.get("address").get("zipCode").asText()).isEqualTo("12345");
        assertThat(itemRepository.findById(item.getId()).orElseThrow().getQuantity()).isEqualTo(8);

        assertThat(duringLock).as("락 대기 중 커넥션 수").hasValue(0);
        assertThat(duringReady).as("PG 준비 호출 중 커넥션 수").hasValue(0);
        assertThat(duringApprove).as("PG 승인 호출 중 커넥션 수").hasValue(0);
    }

    /** 1분 주기 배치가 잠깐 커넥션을 쓸 수 있어, 여러 번 확인한 값 중 최솟값을 쓴다. */
    private int heldConnections() throws InterruptedException {
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < 20; i++) {
            min = Math.min(min, ((HikariDataSource) dataSource).getHikariPoolMXBean().getActiveConnections());
            Thread.sleep(10);
        }
        return min;
    }

    private JsonNode call(User user, MockHttpServletRequestBuilder request) throws Exception {
        String body = mockMvc.perform(request.with(authentication(new UsernamePasswordAuthenticationToken(
                        user.getId(), null, AuthorityUtils.createAuthorityList("ROLE_" + user.getUserRole().name())))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).get("data");
    }
}
