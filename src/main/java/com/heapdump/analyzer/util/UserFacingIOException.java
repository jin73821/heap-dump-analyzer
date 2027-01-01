package com.heapdump.analyzer.util;

import java.io.IOException;

/** 사용자에게 그대로 보여 줄 문구를 담은 {@link IOException}({@link UserFacing}). */
public class UserFacingIOException extends IOException implements UserFacing {

    public UserFacingIOException(String message) { super(message); }

    public UserFacingIOException(String message, Throwable cause) { super(message, cause); }
}
