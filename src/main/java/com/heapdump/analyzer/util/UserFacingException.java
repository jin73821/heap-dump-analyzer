package com.heapdump.analyzer.util;

/** 사용자에게 그대로 보여 줄 문구를 담은 예외({@link UserFacing}). {@code @Transactional} 안에서 던지면 되돌려진다. */
public class UserFacingException extends RuntimeException implements UserFacing {

    public UserFacingException(String message) { super(message); }

    public UserFacingException(String message, Throwable cause) { super(message, cause); }
}
