package com.heapdump.analyzer.util;

/**
 * 문구를 사용자에게 그대로 보여 줘도 되는 예외의 표지 (보안 조치 S6-006).
 * 문구에 절대경로·SQL·내부 주소·다른 예외의 {@code getMessage()} 를 넣지 않는다.
 * 판정은 {@link PublicErrors#isUserFacing} 이 한다.
 */
public interface UserFacing {
}
