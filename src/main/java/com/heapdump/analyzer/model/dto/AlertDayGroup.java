package com.heapdump.analyzer.model.dto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 현황판 '최우선 알람' 처리함의 날짜 묶음 — 오늘 · 어제 · 이전 (2026-12-06 B안).
 * {@link com.heapdump.analyzer.service.AlertBoardService#groupByDay} 가 요청 시점의 날짜로 만든다
 * (수집 스냅샷에 넣지 않는다 — 자정을 넘긴 캐시가 어제 알람을 '오늘' 로 보이게 하면 안 된다).
 * 화면의 필터(미확인/전체·종류·삭제 표시)는 클라이언트가 걸고, 묶음별 건수·빈 묶음 숨김도 그쪽이 맞춘다.
 */
public class AlertDayGroup {

    public static final String TODAY = "today";
    public static final String YESTERDAY = "yesterday";
    public static final String EARLIER = "earlier";

    private final String key;
    private final String label;
    private final List<Entry> entries = new ArrayList<>();

    public AlertDayGroup(String key, String label) {
        this.key = key;
        this.label = label;
    }

    public void add(AlertItem alert, String date, String time) {
        entries.add(new Entry(alert, date, time));
    }

    public String getKey() { return key; }
    public String getLabel() { return label; }
    public List<Entry> getEntries() { return Collections.unmodifiableList(entries); }

    /** 묶음 안의 한 알람 + 화면에 찍을 발생 시각(시:분, 이전 묶음이면 날짜도). */
    public static class Entry {
        private final AlertItem alert;
        private final String date;
        private final String time;

        public Entry(AlertItem alert, String date, String time) {
            this.alert = alert;
            this.date = date;
            this.time = time;
        }

        public AlertItem getAlert() { return alert; }
        /** 이전 묶음만 — 올해면 MM-dd, 다른 해면 yyyy-MM-dd. 오늘·어제는 머리글이 날짜를 말하므로 null */
        public String getDate() { return date; }
        /** HH:mm, 발생 시각을 모르면 — */
        public String getTime() { return time; }
    }
}
