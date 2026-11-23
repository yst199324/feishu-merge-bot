package com.yiyu.mergebot.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.servlet.FilterChain;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 请求体闸门的回归测试。
 *
 * <p>这四条的共性是：一旦破掉，症状都是"服务被打挂"而不是"功能不对"，
 * 而且不会在日常点击流程里暴露出来。所以钉在这里，别让后来的人为了"简化"删掉。</p>
 */
class PayloadLimitFilterTest {

    private static final long LIMIT = 1024L;

    @Test
    @DisplayName("声明长度超限 → 直接 413，后续链根本不被调用")
    void declaredTooLargeIsRejected() throws Exception {
        MockHttpServletRequest request = requestDeclaring(20000L, "{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new PayloadLimitFilter(LIMIT).doFilter(request, response, chain);

        assertEquals(413, response.getStatus());
        assertNull(chain.getRequest(), "超限请求不该进入后续处理链");
        assertTrue(response.getContentAsString().contains("payload too large"));
    }

    @Test
    @DisplayName("正常报文原样放行，内容一个字节都不少")
    void normalPayloadReachesChain() throws Exception {
        byte[] body = "{\"object_kind\":\"merge_request\"}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest request = requestDeclaring(body.length, body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new PayloadLimitFilter(LIMIT).doFilter(request, response, chain);

        assertNotNull(chain.getRequest(), "正常报文必须放行");
        assertEquals(200, response.getStatus());

        ServletRequest passed = chain.getRequest();
        assertEquals(body.length, readAll(passed.getInputStream()).length);
    }

    @Test
    @DisplayName("正好等于上限 → 放行（边界不误杀）")
    void payloadExactlyAtLimitIsAllowed() throws Exception {
        byte[] body = new byte[(int) LIMIT];
        MockHttpServletRequest request = requestDeclaring(LIMIT, body);
        MockFilterChain chain = new MockFilterChain();

        new PayloadLimitFilter(LIMIT).doFilter(request, new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        assertEquals(LIMIT, readAll(chain.getRequest().getInputStream()).length);
    }

    @Test
    @DisplayName("分块传输（没有 Content-Length）读到超限就停，不会把整包吃进内存")
    void chunkedOverLimitStopsReading() throws Exception {
        byte[] body = new byte[(int) LIMIT * 4];
        // -1 = 分块传输，长度事先未知，只能靠包装流边读边计数
        MockHttpServletRequest request = requestDeclaring(-1L, body);
        CapturingChain chain = new CapturingChain();

        new PayloadLimitFilter(LIMIT).doFilter(request, new MockHttpServletResponse(), chain);

        assertNotNull(chain.captured, "分块请求应放行到业务层，由包装流在读取时拦截");
        ServletInputStream stream = chain.captured.getInputStream();
        assertThrows(PayloadLimitFilter.PayloadTooLargeException.class, () -> readAll(stream),
                "读够上限必须抛，而不是继续往内存里搬");
    }

    /** 造一个"声明长度"与"实际内容"可以不一致的请求（真实场景：头里写假的、或分块）。 */
    private MockHttpServletRequest requestDeclaring(long declaredLength, byte[] content) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook/yunxiao") {
            @Override
            public long getContentLengthLong() {
                return declaredLength;
            }
        };
        request.setContent(content);
        return request;
    }

    private static byte[] readAll(ServletInputStream stream) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[256];
        int read;
        while ((read = stream.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    /** 把传下来的 request 存起来，好在测试里手动读流。 */
    private static final class CapturingChain implements FilterChain {

        private ServletRequest captured;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            this.captured = request;
        }
    }
}
