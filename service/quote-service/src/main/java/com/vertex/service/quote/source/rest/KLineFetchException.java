package com.vertex.service.quote.source.rest;

import lombok.Getter;

/** K 线 REST 请求失败。retryAfterMs &gt; 0 表示被交易所限频，需等这么久再请求。 */
@Getter
public class KLineFetchException extends RuntimeException {

    private final long retryAfterMs;

    public KLineFetchException(String message, long retryAfterMs, Throwable cause) {
        super(message, cause);
        this.retryAfterMs = retryAfterMs;
    }

    public KLineFetchException(String message, long retryAfterMs) {
        this(message, retryAfterMs, null);
    }
}
