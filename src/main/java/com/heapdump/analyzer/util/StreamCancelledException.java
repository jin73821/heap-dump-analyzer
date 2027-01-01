package com.heapdump.analyzer.util;

/**
 * 받는 쪽(브라우저)이 사라져 LLM 응답을 더 읽을 이유가 없다 (보안 조치 S8-005).
 * 채팅 컨트롤러의 onChunk 가 전송에 실패하면 던지고, {@code LlmConfigService} 가 업스트림 연결을 끊은 뒤 그대로 다시 던진다.
 * onDone·onError 는 불리지 않는다.
 */
public class StreamCancelledException extends RuntimeException {

    public StreamCancelledException(Throwable cause) { super("client disconnected", cause); }
}
