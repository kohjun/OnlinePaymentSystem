package com.example.payment.domain.model.api;

/** 키를 쓰는 쪽. 사업자의 서버인지 AI 에이전트인지에 따라 줄 수 있는 권한이 다르다. */
public enum ApiKeyKind {
    SERVER,
    AGENT
}
