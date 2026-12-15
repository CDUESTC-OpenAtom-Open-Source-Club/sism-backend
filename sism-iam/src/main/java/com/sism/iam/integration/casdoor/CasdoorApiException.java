package com.sism.iam.integration.casdoor;

/** 学校 Casdoor 调用失败（网络/换码/取 userinfo）。语义同 DingTalkApiException。 */
public class CasdoorApiException extends RuntimeException {

    public CasdoorApiException(String message) {
        super(message);
    }

    public CasdoorApiException(String message, Throwable cause) {
        super(message, cause);
    }
}
