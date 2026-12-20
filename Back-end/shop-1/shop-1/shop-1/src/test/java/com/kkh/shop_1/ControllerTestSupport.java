package com.kkh.shop_1;

import com.kkh.shop_1.security.config.SecurityConfig;
import com.kkh.shop_1.security.jwt.JwtProvider;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

/**
 *
 * 컨트롤러 테스트(@WebMvcTest) 공통 설정.
 * 실제 SecurityConfig를 적용해 인증이 필요한 경로인지까지 함께 검증한다.
 *
 */
@Import(SecurityConfig.class)
public abstract class ControllerTestSupport {

    @MockBean
    protected JwtProvider jwtProvider;

    /** 로그인한 사용자. 실제 JwtProvider처럼 principal에 사용자 ID(Long)를 담는다. */
    protected static RequestPostProcessor loginUser(Long userId) {
        return authentication(new UsernamePasswordAuthenticationToken(userId, null, List.of()));
    }
}
