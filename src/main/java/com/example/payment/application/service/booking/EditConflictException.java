package com.example.payment.application.service.booking;

/** 화면에 띄운 뒤에 다른 곳에서 내용을 바꿔 저장하지 않았다. 관리자 화면에서만 나므로 v1 계약의 오류 코드가 아니다. */
public class EditConflictException extends RuntimeException {

    EditConflictException() {
        super("그사이 다른 곳에서 내용을 바꿨습니다. 바뀐 내용을 확인한 뒤 다시 고쳐 주세요.");
    }
}
