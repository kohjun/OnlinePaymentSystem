package com.example.payment.presentation.controller.v1;

import com.example.payment.application.service.booking.ApiErrorCode;
import com.example.payment.application.service.booking.ApiProblemException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * v1 요청 본문을 계약대로 엄격하게 읽는다.
 *
 * 마켓 API의 매퍼는 모르는 필드를 무시하고 {@code "4"}나 {@code 4.9}도 정수로 받아 준다. 에이전트가 필드 이름이나
 * 형식을 틀렸을 때 조용히 다른 뜻으로 처리하지 않도록 v1에서는 모두 거절한다.
 */
@Component
class StrictJsonReader {

    private final JsonMapper mapper;

    StrictJsonReader(JsonMapper jsonMapper) {
        this.mapper = jsonMapper.rebuild()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .withCoercionConfig(LogicalType.Textual, text -> text
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
                // 숫자를 보내면 선언 순서로 고른 값이 된다.
                .withCoercionConfig(LogicalType.Enum, choice -> choice
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail))
                .build();
    }

    /** MCP 도구의 인자처럼 이미 읽은 JSON 객체에도 같은 검사를 한다. */
    <T> T read(Map<String, Object> object, Class<T> type) {
        return read(mapper.writeValueAsBytes(object), type);
    }

    <T> T read(byte[] body, Class<T> type) {
        try {
            T value = mapper.readValue(body, type);
            if (value == null) {
                throw malformed();
            }
            return value;
        } catch (UnrecognizedPropertyException unknown) {
            throw invalid(unknown, "정의되지 않은 필드입니다.");
        } catch (DatabindException | InputCoercionException mismatched) {
            // InputCoercionException은 자릿수를 넘긴 숫자다.
            throw mismatched.getPath().isEmpty() ? malformed() : invalid(mismatched, "형식이 올바르지 않습니다.");
        } catch (JacksonException unreadable) {
            throw malformed();
        }
    }

    private ApiProblemException invalid(JacksonException failure, String reason) {
        String field = failure.getPath().stream()
                .map(step -> step.getPropertyName() != null ? step.getPropertyName() : String.valueOf(step.getIndex()))
                .collect(Collectors.joining("."));
        return new ApiProblemException(ApiErrorCode.VALIDATION_FAILED, "요청 값이 올바르지 않습니다.",
                Map.of("errors", Map.of(field, reason)));
    }

    private ApiProblemException malformed() {
        return new ApiProblemException(ApiErrorCode.MALFORMED_REQUEST_BODY,
                "요청 본문을 읽을 수 없습니다. JSON 객체와 UTF-8 인코딩인지 확인하세요.");
    }
}
