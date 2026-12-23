package com.example.payment.domain.model.api;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

/** 권한을 공백으로 구분한 한 칸에 저장한다. */
@Converter
public class ApiScopesConverter implements AttributeConverter<Set<ApiScope>, String> {

    @Override
    public String convertToDatabaseColumn(Set<ApiScope> scopes) {
        return scopes.stream().sorted().map(ApiScope::value).collect(Collectors.joining(" "));
    }

    @Override
    public Set<ApiScope> convertToEntityAttribute(String stored) {
        return Arrays.stream(stored.split(" "))
                .map(value -> ApiScope.find(value)
                        .orElseThrow(() -> new IllegalStateException("Unknown API scope: " + value)))
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(ApiScope.class)));
    }
}
