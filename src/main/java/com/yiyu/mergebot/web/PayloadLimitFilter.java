package com.yiyu.mergebot.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 请求体大小闸门。
 *
 * <p>为什么必须有：{@code /webhook/yunxiao} 是公网入口，Spring 收到 {@code @RequestBody}
 * 会把整个包读进内存。没有上限的话，任何人（连 token 都不用带）POST 一个几百兆的
 * 体积就能把堆打爆、把日志盘写满 —— 而且在参数解析阶段就发生了，
 * 业务代码里的任何校验都来不及执行。</p>
 *
 * <p>所以拦在最前面（{@link Ordered#HIGHEST_PRECEDENCE}），两道：</p>
 * <ol>
 *   <li><b>带了 Content-Length 且超限</b> —— 直接 413，一个字节都不读；</li>
 *   <li><b>没带（分块传输）或声明造假</b> —— 包装输入流边读边计数，读够上限就抛，
 *       Spring 会把它转成 400。这一道保证的是"内存不会被吃穿"，返回码是次要的。</li>
 * </ol>
 *
 * <p>监听服务那边也有 2 MB 上限，两个值默认对齐；任何一侧调小都不会造成
 * "这边收了、那边不收"的往复重试。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PayloadLimitFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(PayloadLimitFilter.class);

    private final long maxPayloadBytes;

    public PayloadLimitFilter(@Value("${mergebot.max-payload-bytes:2097152}") long maxPayloadBytes) {
        this.maxPayloadBytes = maxPayloadBytes;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletRequest httpRequest = (HttpServletRequest) request;
        HttpServletResponse httpResponse = (HttpServletResponse) response;

        long declared = httpRequest.getContentLengthLong();
        // Content-Length 为 -1 表示分块传输，长度此时未知，交给第二道
        if (declared > maxPayloadBytes) {
            reject(httpRequest, httpResponse, declared,
                    "声明长度超限。云效报文通常几 KB，这个量基本是扫描器或配错了地址");
            return;
        }
        chain.doFilter(new LimitedRequest(httpRequest, maxPayloadBytes), httpResponse);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response,
                        long declared, String reason) throws IOException {
        log.error("拒绝超大请求体 from={} {} {} declaredBytes={} limit={} —— {}",
                request.getRemoteAddr(), request.getMethod(), request.getRequestURI(),
                declared, maxPayloadBytes, reason);
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("payload too large");
    }

    /**
     * 包一层，读超上限就抛。
     *
     * <p>只覆盖 {@code read} 系列：{@code @RequestBody} 收报文一定走它，
     * 所以 {@code /webhook/yunxiao} 与 {@code /internal/yunxiao} 这两条主链路都被管住了。</p>
     *
     * <p>{@code @RequestParam} 的表单解析（{@code /webhook/flow}）由 Tomcat 内部读，
     * 绕不到这里 —— 那条路靠第一步的 {@code Content-Length} 检查兜着
     * （表单提交一定会带这个头）。两道合起来覆盖了实际会遇到的请求形态。</p>
     */
    private static final class LimitedRequest extends HttpServletRequestWrapper {

        private final long limit;

        private LimitedRequest(HttpServletRequest request, long limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            return new LimitedInputStream(super.getInputStream(), limit);
        }
    }

    /** 计数式输入流。超过上限抛 {@link PayloadTooLargeException}（一种 IOException）。 */
    private static final class LimitedInputStream extends ServletInputStream {

        private final ServletInputStream delegate;
        private final long limit;
        private long total;

        private LimitedInputStream(ServletInputStream delegate, long limit) {
            this.delegate = delegate;
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int single = delegate.read();
            if (single >= 0) {
                count(1);
            }
            return single;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = delegate.read(buffer, offset, length);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        private void count(int delta) throws PayloadTooLargeException {
            total += delta;
            if (total > limit) {
                throw new PayloadTooLargeException(limit);
            }
        }

        @Override
        public int available() throws IOException {
            return delegate.available();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            delegate.setReadListener(listener);
        }
    }

    /**
     * 读超上限。
     *
     * <p>故意做成受检异常的子类（IOException），这样 Spring 的报文解析会正常中止，
     * 不会出现"读了一半继续解析"的半截状态。</p>
     */
    public static class PayloadTooLargeException extends IOException {

        private static final long serialVersionUID = 1L;

        PayloadTooLargeException(long limit) {
            super("请求体超过上限 " + limit + " 字节");
        }
    }
}
