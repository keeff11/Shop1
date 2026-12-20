package com.kkh.shop_1;

import com.kkh.shop_1.domain.item.repository.ItemSearchRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

@SpringBootTest
class Shop1ApplicationTests {

	// Elasticsearch 없이도 나머지 빈 구성이 정상인지 확인한다.
	@MockBean
	private ItemSearchRepository itemSearchRepository;

	@Test
	void contextLoads() {
	}

}
