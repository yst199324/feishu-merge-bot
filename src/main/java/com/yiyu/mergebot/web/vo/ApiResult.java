package com.yiyu.mergebot.web.vo;

import lombok.Data;

/**
 * 调试接口的统一响应体。
 *
 * 之前每个接口成功时返回 Map、失败时返回一个字符串，同一个 URL 会出现两种完全不同的
 * 结构，脚本没法统一解析，看返回值的人也得先猜这次是哪种。
 * 现在统一成 {success, message, data}：成功看 data，失败看 message。
 *
 * 只用于 /test/* 这类调试接口。云效和飞书回调那三个入口必须按对方要求的格式回，
 * 不能套这个壳（云效只认 HTTP 状态码，飞书认卡片 JSON）。
 *
 * @param <T> data 的具体类型，由各接口的 VO 决定
 */
@Data
public class ApiResult<T> {

    /** 本次调用是否成功。false 时 data 为 null，看 message */
    private boolean success;

    /** 失败原因；成功时为 null */
    private String message;

    /** 成功时的业务数据 */
    private T data;

    public static <T> ApiResult<T> ok(T data) {
        ApiResult<T> result = new ApiResult<>();
        result.success = true;
        result.data = data;
        return result;
    }

    public static <T> ApiResult<T> fail(String message) {
        ApiResult<T> result = new ApiResult<>();
        result.success = false;
        result.message = message;
        return result;
    }
}
