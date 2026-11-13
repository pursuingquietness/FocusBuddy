package com.sharkat.aiagent.focusbuddy.auth;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public interface WeChatGateway {
    boolean enabled();
    String appId();
    String openId(String code);
    Image qrCode(String scene);

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信暂时不可用，请稍后重试。");
    }

    record Image(String contentType, byte[] bytes) { }
}
