package com.vertex.api.config;

/** 写日志前去掉密钥 */
public final class Secrets {

    private Secrets() {
    }

    public static String redact(String text, String secret) {
        if (text == null || secret == null || secret.isEmpty()) return text;
        return text.replace(secret, "***");
    }
}
