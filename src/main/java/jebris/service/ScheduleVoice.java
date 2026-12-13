package jebris.service;

import java.sql.SQLException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jebris.dao.ScheduleDAO;
import jebris.dto.Schedule;

/**
 * 말로 하는 일정 수정·취소·완료, 재질문, 저장 전 확인, 되돌리기, 중복·충돌 알림 (SCHED-01).
 *
 * 모두 규칙과 로컬 DB만으로 판단한다. flash-next를 부르지 않고 일정 정보를 밖으로 보내지 않는다 (ADR-014).
 * 회원마다 "대기 중인 질문" 하나와 "되돌릴 작업" 하나를 메모리에 잠깐 보관한다. 서버를 다시 켜면 사라진다.
 */
final class ScheduleVoice {

    enum Action { MOVE, CANCEL, COMPLETE }

    static final int PENDING_MINUTES = 5;
    static final int UNDO_MINUTES = 10;
    /** SCHEDULE에는 끝 시각이 없어서 일정 길이를 1시간으로 보고 겹침을 판단한다. */
    private static final int MAX_CHOICES = 5;
    private static final int MAX_MEMBERS = 2000;

    private static final Pattern MOVE_VERB = Pattern.compile("옮겨|옮기|바꿔|바꾸|변경|미뤄|미루|당겨|당기|늦춰|연기|수정");
    private static final Pattern CANCEL_VERB = Pattern.compile("취소|삭제|지워|지우|없애|빼\\s*줘|빼\\s*주");
    private static final Pattern COMPLETE_VERB = Pattern.compile("완료|끝났|끝냈|다\\s*했|마쳤");
    private static final Pattern UNDO = Pattern.compile("되돌리|되돌려|실행\\s*취소|원래대로");
    private static final Pattern SCHEDULE_WORD = Pattern.compile("일정|약속|스케줄");
    // 일정 조회: "내일 일정 뭐 있어?", "이번 주 일정 알려줘", "오늘 할 일 정리해줘"
    private static final Pattern QUERY_NOUN = Pattern.compile("일정|약속|스케줄|할\\s*일|예정");
    private static final Pattern QUERY_ASK = Pattern.compile(
            "뭐|무슨|뭔|있어|있나|있니|있냐|있을까|있는지|있지|알려|보여|말해|읊어|확인|정리|브리핑|몇\\s*개|어때|어떻게\\s*돼");
    private static final Pattern WHAT_IS_ON = Pattern.compile("뭐\\s*있|무슨\\s*일");
    private static final Pattern ADD_VERB = Pattern.compile("추가|등록|잡아|잡아줘|넣어|기억해|만들어|저장");
    /** 규칙으로 날짜를 못 정하는 표현. 이런 말은 flash-next에 맡긴다. */
    private static final Pattern UNPARSED_DATE = Pattern.compile("어제|그제|그저께|엊그제|작년|내년|올해|지난달|저번\\s*달");
    private static final Pattern MONTH_ONLY = Pattern.compile("(\\d{1,2})\\s*월(?!\\s*\\d)");
    static final int MAX_LISTED = 10;
    /** "(을|를) ... (으)로 옮겨줘"의 '로' */
    private static final Pattern TO = Pattern.compile("(으로|로)\\s*(?=옮|바꿔|바꾸|변경|미뤄|미루|당겨|당기|늦춰|연기|수정|해)");
    private static final Pattern SHIFT = Pattern.compile(
            "(?:(\\d{1,2}|한|두|세|네|다섯)\\s*시간\\s*(반)?|(\\d{1,3})\\s*분)\\s*(?:만|정도)?\\s*"
            + "(뒤로|늦게|미뤄|미루|늦춰|연기|앞으로|일찍|당겨|당기|앞당겨)");
    private static final Pattern YES = Pattern.compile(
            "^(?:(응|네|예|어|그래|좋아|맞아|ㅇㅇ|오케이|ok)요?(?![가-힣a-z])|저장|등록|그렇게)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NO = Pattern.compile("^(아니|아뇨|취소|됐어|그만|안\\s*해|하지\\s*마|저장하지)");
    /** 짧은 번호 답만 받는다 ("1번", "2", "2번 거"). "10시로" 같은 말은 번호가 아니다. */
    private static final Pattern CHOICE_DIGIT = Pattern.compile("^(\\d)\\s*(번째|번)?\\s*(거|것|일정|이요|요)?\\s*[.!]?$");
    private static final Pattern CHOICE_WORD = Pattern.compile("(첫|두|세|네|다섯)\\s*번?\\s*째|마지막");
    private static final Pattern PARTICLE = Pattern.compile("(을|를|이|가|은|는|도|랑|하고|에서|에|의)$");
    private static final List<String> STOPWORDS = List.of("일정", "약속", "스케줄", "거", "것", "좀", "꼭", "제발",
            "해줘", "해", "줘", "주세요", "그리고", "나", "내", "제", "방금", "그", "이", "저", "하는", "있는", "잡힌", "잡은");

    private static final DateTimeFormatter CARD_DATE = DateTimeFormatter.ofPattern("M월 d일(E)", Locale.KOREAN);
    private static final DateTimeFormatter DAY_ONLY = DateTimeFormatter.ofPattern("d일 EEEE", Locale.KOREAN);
    private static final DateTimeFormatter SPOKEN_DATE = DateTimeFormatter.ofPattern("M월 d일 EEEE", Locale.KOREAN);

    private record Change(LocalDate date, ScheduleTime.Time time, int shiftMinutes) {
        boolean empty() {
            return date == null && time == null && shiftMinutes == 0;
        }
    }

    private record PendingChoice(Action action, List<Long> ids, Change change, LocalDateTime expires) {
    }

    private record PendingConfirm(Schedule draft, LocalDateTime expires) {
    }

    /** before가 있으면 그 상태로 되돌리고, 없으면 새로 만든 일정(createdId)을 지운다. */
    private record Undo(long memberId, Schedule before, long createdId, String title, LocalDateTime expires) {
    }

    private static final class State {
        Object pending;
        Undo undo;
    }

    private final ScheduleDAO dao;
    private final Map<Long, State> states = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, State> eldest) {
            return size() > MAX_MEMBERS;
        }
    };

    ScheduleVoice(ScheduleDAO dao) {
        this.dao = dao;
    }

    private State state(long memberId) {
        synchronized (states) {
            return states.computeIfAbsent(memberId, id -> new State());
        }
    }

    // ------------------------------------------------------------------ 진입점

    /**
     * 규칙으로 처리할 수 있는 일정 발화면 답을 돌려준다. 아니면 비어 있고, 이때 대기 중인 질문은 버린다.
     */
    Optional<AssistantReply> handle(long memberId, String raw, LocalDateTime now) {
        String text = raw.strip();
        State st = state(memberId);
        synchronized (st) {
            try {
                Object pending = st.pending;
                st.pending = null;
                if (pending instanceof PendingChoice c && c.expires().isAfter(now)) {
                    Optional<AssistantReply> r = answerChoice(memberId, st, c, text, now);
                    if (r.isPresent()) {
                        return r;
                    }
                } else if (pending instanceof PendingConfirm c && c.expires().isAfter(now)) {
                    Optional<AssistantReply> r = answerConfirm(memberId, st, c, text, now);
                    if (r.isPresent()) {
                        return r;
                    }
                }
                if (UNDO.matcher(text).find()) {
                    return Optional.of(undo(st, now));
                }
                Optional<AssistantReply> listed = query(memberId, text, now);
                if (listed.isPresent()) {
                    return listed;
                }
                return command(memberId, st, text, now);
            } catch (SQLException e) {
                e.printStackTrace();
                return Optional.of(dbFail());
            }
        }
    }

    /**
     * flash-next가 add_schedule로 해석한 일정을 저장한다.
     * 시각을 말하지 않았으면 시간 미정으로 저장한다.
     * 날짜가 흐릿하거나 같은 날 같은 일정이 있으면 저장하지 않고 먼저 묻는다.
     */
    AssistantReply saveFromModel(long memberId, String text, Schedule draft, String modelAnswer, LocalDateTime now) {
        State st = state(memberId);
        synchronized (st) {
            st.pending = null;
            try {
                if (ScheduleTime.lacksTime(text)) {
                    // 시각을 말하지 않았으면 임의 시각 대신 시간 미정으로 둔다
                    draft.setStartAt(Schedule.unsetOn(draft.getStartAt().toLocalDate()));
                    modelAnswer = null;
                }
                List<String> reasons = new ArrayList<>();
                if (ScheduleTime.isVague(text, now.toLocalDate())) {
                    reasons.add("날짜나 시간이 정확하지 않아서 먼저 확인할게요.");
                }
                List<Schedule> sameDay = sameDay(memberId, draft.getStartAt().toLocalDate());
                List<Schedule> dups = ScheduleClash.duplicates(draft, sameDay);
                if (!dups.isEmpty()) {
                    Schedule d = dups.get(0);
                    reasons.add("같은 날 '" + d.getTitle() + "' 일정이 이미 "
                            + (d.isTimeUnset() ? "시간 미정으로" : spokenTime(d.getStartAt().toLocalTime()) + "에") + " 있어요.");
                }
                if (reasons.isEmpty()) {
                    return insert(memberId, st, draft, modelAnswer, now);
                }
                st.pending = new PendingConfirm(copy(draft), now.plusMinutes(PENDING_MINUTES));
                AssistantReply reply = reply("confirm_schedule", String.join(" ", reasons) + " '" + draft.getTitle()
                        + "' 일정을 " + spoken(draft.getStartAt()) + (dups.isEmpty() ? "로 저장할까요?" : "에 하나 더 저장할까요?"));
                Map<String, Object> card = card("confirm", "add", List.of(draft), conflicts(memberId, draft, sameDay), false);
                card.put("duplicate", !dups.isEmpty());
                card.put("buttons", List.of(button("저장", "응, 저장해"), button("저장 안 함", "아니, 저장하지 마")));
                reply.setScheduleCard(card);
                return reply;
            } catch (SQLException e) {
                e.printStackTrace();
                return dbFail();
            }
        }
    }

    // ------------------------------------------------------------------ 대기 중인 질문

    private Optional<AssistantReply> answerChoice(long memberId, State st, PendingChoice c, String text, LocalDateTime now)
            throws SQLException {
        if (NO.matcher(text).find()) {
            return Optional.of(reply(intentOf(c.action()), "알겠어요. 그대로 둘게요."));
        }
        int index = choiceIndex(text, c.ids().size());
        if (index < 0) {
            // "축구 연습 거"처럼 이름으로 고르는 경우
            List<Schedule> named = new ArrayList<>();
            List<String> tokens = keywords(text);
            int best = 0;
            for (long id : c.ids()) {
                Schedule s = dao.findById(memberId, id);
                int sc = s == null || tokens.isEmpty() || !"PLANNED".equals(s.getStatus()) ? 0 : score(s, text, tokens);
                if (sc > best) {
                    best = sc;
                    named.clear();
                }
                if (sc > 0 && sc == best) {
                    named.add(s);
                }
            }
            if (named.size() != 1) {
                return Optional.empty();
            }
            return Optional.of(execute(memberId, st, c.action(), named.get(0), c.change(), now));
        }
        Schedule s = dao.findById(memberId, c.ids().get(index));
        if (s == null || !"PLANNED".equals(s.getStatus())) {
            return Optional.of(reply(intentOf(c.action()), "그 일정은 이미 바뀌었거나 지워졌어요. 다시 말씀해 주세요."));
        }
        return Optional.of(execute(memberId, st, c.action(), s, c.change(), now));
    }

    private Optional<AssistantReply> answerConfirm(long memberId, State st, PendingConfirm c, String text, LocalDateTime now)
            throws SQLException {
        if (NO.matcher(text).find()) {
            return Optional.of(reply("confirm_schedule", "알겠어요. 저장하지 않았어요."));
        }
        Schedule draft = copy(c.draft());
        if (YES.matcher(text).find()) {
            return Optional.of(insert(memberId, st, draft, null, now));
        }
        ScheduleTime.DateRange date = ScheduleTime.findDate(text, now.toLocalDate());
        ScheduleTime.Time time = ScheduleTime.findTime(text);
        if ((date == null || date.vague()) && time == null) {
            return Optional.empty();
        }
        LocalDate d = date == null || date.vague() ? draft.getStartAt().toLocalDate() : date.from();
        LocalTime t = time == null ? draft.getStartAt().toLocalTime() : time.guess();
        draft.setStartAt(d.atTime(t));
        return Optional.of(insert(memberId, st, draft, null, now));
    }

    private static int choiceIndex(String text, int size) {
        Matcher m = CHOICE_DIGIT.matcher(text);
        int n = -1;
        if (m.find()) {
            n = Integer.parseInt(m.group(1));
        } else {
            Matcher w = CHOICE_WORD.matcher(text);
            if (w.find()) {
                n = "마지막".equals(w.group()) ? size : ScheduleTime.number(w.group(1).equals("첫") ? "한" : w.group(1));
            }
        }
        return n >= 1 && n <= size ? n - 1 : -1;
    }

    // ------------------------------------------------------------------ 수정·취소·완료

    // ------------------------------------------------------------------ 일정 조회

    /** 날짜로 정할 수 있는 일정 조회는 flash-next 없이 바로 답한다 (ADR-014). 기간이 없으면 오늘. */
    private Optional<AssistantReply> query(long memberId, String text, LocalDateTime now) throws SQLException {
        if (action(text) != null || ADD_VERB.matcher(text).find() || !QUERY_ASK.matcher(text).find()
                || UNPARSED_DATE.matcher(text).find()) {
            return Optional.empty();
        }
        LocalDate today = now.toLocalDate();
        ScheduleTime.DateRange range = ScheduleTime.findDate(text, today);
        Matcher month = MONTH_ONLY.matcher(text);
        if (range == null && month.find()) {
            int mm = Integer.parseInt(month.group(1));
            if (mm < 1 || mm > 12) {
                return Optional.empty();
            }
            LocalDate first = LocalDate.of(today.getYear(), mm, 1);
            if (first.plusMonths(1).isBefore(today.withDayOfMonth(1))) {
                first = first.plusYears(1);
            }
            range = new ScheduleTime.DateRange(first, first.plusMonths(1), true);
        }
        if (!QUERY_NOUN.matcher(text).find() && !(range != null && WHAT_IS_ON.matcher(text).find())) {
            return Optional.empty();
        }
        if (range == null) {
            range = new ScheduleTime.DateRange(today, today.plusDays(1), false);
        }
        List<Schedule> found = dao.findBetween(memberId, range.from().atStartOfDay(), range.to().atStartOfDay());
        List<Schedule> planned = found.stream().filter(s -> "PLANNED".equals(s.getStatus())).toList();
        long done = found.size() - planned.size();
        boolean oneDay = range.exact();
        String label = rangeLabel(range, today);

        StringBuilder answer = new StringBuilder();
        if (planned.isEmpty()) {
            answer.append(label).append(switch (label) {
                case "오늘", "내일" -> "은";
                case "모레" -> "는";
                default -> label.endsWith("까지") ? "는" : "에는";
            }).append(" 예정된 일정이 없어요.");
        } else {
            answer.append(label).append(" 일정은 ").append(planned.size()).append("개예요. ");
            List<String> spokenItems = new ArrayList<>();
            for (Schedule s : planned.subList(0, Math.min(3, planned.size()))) {
                String when = s.isTimeUnset() ? "시간 미정" : spokenTime(s.getStartAt().toLocalTime());
                spokenItems.add((oneDay ? "" : s.getStartAt().format(DAY_ONLY) + " ") + when + " " + s.getTitle());
            }
            answer.append(String.join(", ", spokenItems));
            answer.append(planned.size() > 3 ? " 외에 " + (planned.size() - 3) + "개가 더 있어요." : "이에요.");
        }
        if (done > 0) {
            answer.append(" 완료한 일정은 ").append(done).append("개예요.");
        }
        AssistantReply reply = reply("query_schedule", answer.toString());
        if (!found.isEmpty()) {
            List<Schedule> shown = new ArrayList<>(planned);
            shown.addAll(found.stream().filter(s -> !"PLANNED".equals(s.getStatus())).toList());
            reply.setScheduleCard(card("list", "query", shown.subList(0, Math.min(MAX_LISTED, shown.size())), List.of(), false));
        }
        return Optional.of(reply);
    }

    private static String rangeLabel(ScheduleTime.DateRange r, LocalDate today) {
        if (r.exact()) {
            long days = java.time.temporal.ChronoUnit.DAYS.between(today, r.from());
            if (days == 0) return "오늘";
            if (days == 1) return "내일";
            if (days == 2) return "모레";
            return r.from().format(SPOKEN_DATE);
        }
        return r.from().format(CARD_DATE) + "부터 " + r.to().minusDays(1).format(CARD_DATE) + "까지";
    }

    private Optional<AssistantReply> command(long memberId, State st, String text, LocalDateTime now) throws SQLException {
        if (text.endsWith("?")) {
            return Optional.empty();
        }
        Action action = action(text);
        if (action == null) {
            return Optional.empty();
        }
        String target = text;
        Change change = new Change(null, null, 0);
        if (action == Action.MOVE) {
            Matcher shift = SHIFT.matcher(text);
            if (shift.find()) {
                change = new Change(null, null, shiftMinutes(shift));
                target = text.substring(0, shift.start()) + " " + text.substring(shift.end());
            } else {
                Matcher to = TO.matcher(text);
                Matcher run = to.find() ? ScheduleTime.trailingRun(text.substring(0, to.start())) : null;
                if (run == null) {
                    return Optional.empty(); // 새 날짜·시각이 없으면 flash-next가 되묻는다
                }
                String newPart = run.group();
                ScheduleTime.DateRange nd = ScheduleTime.findDate(newPart, now.toLocalDate());
                ScheduleTime.Time nt = ScheduleTime.findTime(newPart);
                if (nd != null && nd.vague() && nt == null) {
                    return Optional.of(reply("update_schedule", "몇 월 며칠 몇 시로 옮길지 정확히 말씀해 주세요."));
                }
                change = new Change(nd == null || nd.vague() ? null : nd.from(), nt, 0);
                target = text.substring(0, run.start());
            }
            if (change.empty()) {
                return Optional.empty();
            }
        }

        LocalDate today = now.toLocalDate();
        ScheduleTime.DateRange when = ScheduleTime.findDate(target, today);
        ScheduleTime.Time at = ScheduleTime.findTime(target);
        List<String> tokens = keywords(target);
        boolean mentions = SCHEDULE_WORD.matcher(text).find();

        LocalDate from = when != null ? when.from() : today.minusDays(7);
        LocalDate to = when != null ? when.to() : today.plusDays(60);
        List<Schedule> pool = new ArrayList<>();
        for (Schedule s : dao.findBetween(memberId, from.atStartOfDay(), to.atStartOfDay())) {
            if ("PLANNED".equals(s.getStatus()) && (at == null || !s.isTimeUnset() && at.matches(s.getStartAt().toLocalTime()))) {
                pool.add(s);
            }
        }
        List<Schedule> found = pool;
        if (!tokens.isEmpty()) {
            int best = 0;
            List<Schedule> top = new ArrayList<>();
            for (Schedule s : pool) {
                int sc = score(s, target, tokens);
                if (sc > best) {
                    best = sc;
                    top.clear();
                }
                if (sc > 0 && sc == best) {
                    top.add(s);
                }
            }
            found = top;
            if (found.isEmpty() && when == null && at == null && !mentions) {
                return Optional.empty(); // 일정 이야기가 아닌 "이 문장 바꿔줘" 같은 말
            }
        } else if (when == null && at == null && !mentions) {
            return Optional.empty();
        }

        if (found.isEmpty()) {
            return Optional.of(reply(intentOf(action), "말씀하신 일정을 찾지 못했어요. 날짜와 일정 이름을 함께 말씀해 주세요."));
        }
        if (found.size() == 1) {
            return Optional.of(execute(memberId, st, action, found.get(0), change, now));
        }
        List<Schedule> options = found.subList(0, Math.min(MAX_CHOICES, found.size()));
        st.pending = new PendingChoice(action, options.stream().map(Schedule::getScheduleId).toList(), change,
                now.plusMinutes(PENDING_MINUTES));
        AssistantReply reply = reply(intentOf(action), "해당하는 일정이 " + found.size() + "개 있어요. 몇 번째 일정을 "
                + verbOf(action) + "? 번호로 말씀해 주세요.");
        Map<String, Object> card = card("choose", actionName(action), options, List.of(), false);
        List<Map<String, Object>> items = itemsOf(card);
        for (int i = 0; i < items.size(); i++) {
            items.get(i).put("say", (i + 1) + "번");
        }
        card.put("buttons", List.of(button("그대로 두기", "아니, 그대로 둬")));
        reply.setScheduleCard(card);
        return Optional.of(reply);
    }

    private AssistantReply execute(long memberId, State st, Action action, Schedule s, Change change, LocalDateTime now)
            throws SQLException {
        Schedule before = copy(s);
        Schedule after = copy(s);
        String answer;
        List<Schedule> conflicts = List.of();
        switch (action) {
            case MOVE -> {
                if (change.shiftMinutes() != 0 && s.isTimeUnset()) {
                    return reply("update_schedule", "'" + s.getTitle() + "' 일정은 시간이 아직 미정이에요. "
                            + "'" + s.getTitle() + "를 8시로 옮겨줘'처럼 몇 시로 할지 말씀해 주세요.");
                }
                LocalDateTime start = change.shiftMinutes() != 0 ? s.getStartAt().plusMinutes(change.shiftMinutes())
                        : (change.date() != null ? change.date() : s.getStartAt().toLocalDate()).atTime(
                                change.time() == null ? s.getStartAt().toLocalTime()
                                        : s.isTimeUnset() ? change.time().guess()
                                        : change.time().near(s.getStartAt().toLocalTime()));
                if (start.equals(s.getStartAt())) {
                    return reply("update_schedule", "'" + s.getTitle() + "' 일정은 이미 " + spoken(start) + "이에요.");
                }
                if (start.isBefore(now.minusMinutes(1))) {
                    return reply("update_schedule", "지난 시간으로는 옮길 수 없어요. " + spoken(start) + "은 이미 지났어요.");
                }
                after.setStartAt(start);
                if (dao.update(after) == 0) {
                    return reply("update_schedule", "일정을 찾지 못했어요. 다시 말씀해 주세요.");
                }
                conflicts = conflicts(memberId, after, sameDay(memberId, start.toLocalDate()));
                answer = "'" + s.getTitle() + "' 일정을 " + spoken(start) + "로 옮겼어요.";
            }
            case CANCEL -> {
                if (dao.updateStatus(memberId, s.getScheduleId(), "CANCELED") == 0) {
                    return reply("cancel_schedule", "일정을 찾지 못했어요. 다시 말씀해 주세요.");
                }
                after.setStatus("CANCELED");
                answer = spoken(s.getStartAt()) + " '" + s.getTitle() + "' 일정을 취소했어요.";
            }
            default -> {
                if (dao.updateStatus(memberId, s.getScheduleId(), "DONE") == 0) {
                    return reply("complete_schedule", "일정을 찾지 못했어요. 다시 말씀해 주세요.");
                }
                after.setStatus("DONE");
                answer = "'" + s.getTitle() + "' 일정을 완료로 표시했어요. 수고하셨어요.";
            }
        }
        st.undo = new Undo(memberId, before, 0, s.getTitle(), now.plusMinutes(UNDO_MINUTES));
        AssistantReply reply = reply(intentOf(action), answer + conflictSentence(conflicts));
        reply.setScheduleChanged(true);
        Map<String, Object> card = card("result", actionName(action), List.of(after), conflicts, true);
        if (action == Action.MOVE) {
            itemsOf(card).get(0).put("before", cardWhen(before.getStartAt()));
        }
        reply.setScheduleCard(card);
        return reply;
    }

    private AssistantReply insert(long memberId, State st, Schedule draft, String modelAnswer, LocalDateTime now)
            throws SQLException {
        long id = dao.insert(draft);
        draft.setScheduleId(id);
        List<Schedule> conflicts = conflicts(memberId, draft, sameDay(memberId, draft.getStartAt().toLocalDate()));
        st.undo = new Undo(memberId, null, id, draft.getTitle(), now.plusMinutes(UNDO_MINUTES));
        String base = modelAnswer == null || modelAnswer.isBlank()
                ? "'" + draft.getTitle() + "' 일정을 " + spoken(draft.getStartAt()) + "에 저장했어요."
                        + (draft.isTimeUnset() ? " 시간은 미정으로 두었어요. 정해지면 말씀해 주세요." : "")
                : modelAnswer;
        AssistantReply reply = reply("add_schedule", base + conflictSentence(conflicts));
        reply.setScheduleChanged(true);
        reply.setScheduleCard(card("result", "add", List.of(draft), conflicts, id > 0));
        return reply;
    }

    // ------------------------------------------------------------------ 되돌리기

    private AssistantReply undo(State st, LocalDateTime now) throws SQLException {
        Undo u = st.undo;
        st.undo = null;
        if (u == null || !u.expires().isAfter(now)) {
            return reply("undo_schedule", "되돌릴 일정 작업이 없어요. 되돌리기는 " + UNDO_MINUTES + "분 안에 해 주세요.");
        }
        if (u.before() == null) {
            if (u.createdId() <= 0) {
                return reply("undo_schedule", "되돌릴 일정 작업이 없어요.");
            }
            Schedule created = dao.findById(u.memberId(), u.createdId());
            dao.delete(u.memberId(), u.createdId());
            AssistantReply reply = reply("undo_schedule", "되돌렸어요. 방금 저장한 '" + u.title() + "' 일정을 지웠어요.");
            reply.setScheduleChanged(true);
            if (created != null) {
                created.setStatus("CANCELED");
                reply.setScheduleCard(card("result", "undo", List.of(created), List.of(), false));
            }
            return reply;
        }
        if (dao.update(u.before()) == 0) {
            return reply("undo_schedule", "그 일정을 찾지 못해서 되돌리지 못했어요.");
        }
        AssistantReply reply = reply("undo_schedule", "되돌렸어요. '" + u.title() + "' 일정을 "
                + spoken(u.before().getStartAt()) + " 예정으로 돌려놓았어요.");
        reply.setScheduleChanged(true);
        reply.setScheduleCard(card("result", "undo", List.of(u.before()), List.of(), false));
        return reply;
    }

    // ------------------------------------------------------------------ 판단 도우미

    static Action action(String text) {
        boolean move = MOVE_VERB.matcher(text).find();
        boolean cancel = CANCEL_VERB.matcher(text).find();
        if (move && (TO.matcher(text).find() || SHIFT.matcher(text).find())) {
            return Action.MOVE;
        }
        if (cancel) {
            return Action.CANCEL;
        }
        if (COMPLETE_VERB.matcher(text).find()) {
            return Action.COMPLETE;
        }
        return move ? Action.MOVE : null;
    }

    private static int shiftMinutes(Matcher m) {
        int minutes = m.group(1) != null ? ScheduleTime.number(m.group(1)) * 60 + (m.group(2) != null ? 30 : 0)
                : Integer.parseInt(m.group(3));
        return m.group(4).matches("앞으로|일찍|당겨|당기|앞당겨") ? -minutes : minutes;
    }

    /** 일정 이름을 찾는 데 쓸 낱말. 날짜·시각, 동사, 조사, 군말을 뺀다. */
    static List<String> keywords(String text) {
        List<String> tokens = new ArrayList<>();
        for (String w : ScheduleTime.withoutDateTime(text).split("[\\s,.!~]+")) {
            if (w.isEmpty() || MOVE_VERB.matcher(w).find() || CANCEL_VERB.matcher(w).find()
                    || COMPLETE_VERB.matcher(w).find() || UNDO.matcher(w).find()) {
                continue;
            }
            String t = w;
            Matcher p = PARTICLE.matcher(t);
            if (p.find() && t.length() - p.group().length() >= 2) {
                t = t.substring(0, p.start());
            }
            if (!t.isEmpty() && !STOPWORDS.contains(t) && !SCHEDULE_WORD.matcher(t).matches()) {
                tokens.add(normalize(t));
            }
        }
        return tokens;
    }

    private static int score(Schedule s, String text, List<String> tokens) {
        String title = normalize(s.getTitle());
        if (title.isEmpty()) {
            return 0;
        }
        int score = normalize(text).contains(title) ? 10 : 0;
        for (String t : tokens) {
            if (title.contains(t) || t.contains(title)) {
                score++;
            }
        }
        return score;
    }

    private static String normalize(String s) {
        return s == null ? "" : Normalizer.normalize(s, Normalizer.Form.NFC).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private List<Schedule> sameDay(long memberId, LocalDate day) throws SQLException {
        return dao.findBetween(memberId, day.atStartOfDay(), day.plusDays(1).atStartOfDay()).stream()
                .filter(s -> "PLANNED".equals(s.getStatus()))
                .toList();
    }

    private static List<Schedule> conflicts(long memberId, Schedule target, List<Schedule> sameDay) {
        return ScheduleClash.conflicts(target, sameDay);
    }

    private static String conflictSentence(List<Schedule> conflicts) {
        if (conflicts.isEmpty()) {
            return "";
        }
        Schedule c = conflicts.get(0);
        return " 참고로 같은 시간대에 '" + c.getTitle() + "' 일정이 " + spokenTime(c.getStartAt().toLocalTime())
                + "에 있어요" + (conflicts.size() > 1 ? " 외 " + (conflicts.size() - 1) + "개가 더 있어요." : ".");
    }

    // ------------------------------------------------------------------ 답변·카드

    private static AssistantReply reply(String intent, String answer) {
        AssistantReply r = new AssistantReply();
        r.setIntent(intent);
        r.setAnswer(answer);
        return r;
    }

    private static AssistantReply dbFail() {
        return reply("chat", "일정을 처리하는 중에 문제가 생겼어요. 잠시 후 다시 시도해 주세요.");
    }

    private static String intentOf(Action a) {
        return switch (a) {
            case MOVE -> "update_schedule";
            case CANCEL -> "cancel_schedule";
            default -> "complete_schedule";
        };
    }

    private static String actionName(Action a) {
        return switch (a) {
            case MOVE -> "move";
            case CANCEL -> "cancel";
            default -> "complete";
        };
    }

    private static String verbOf(Action a) {
        return switch (a) {
            case MOVE -> "옮길까요";
            case CANCEL -> "취소할까요";
            default -> "완료로 표시할까요";
        };
    }

    /** 시간 미정이면 날짜만 말한다 */
    static String spoken(LocalDateTime t) {
        return Schedule.isTimeUnset(t) ? t.format(SPOKEN_DATE) : t.format(SPOKEN_DATE) + " " + spokenTime(t.toLocalTime());
    }

    static String spokenTime(LocalTime t) {
        if (Schedule.TIME_UNSET.equals(t)) {
            return "시간 미정";
        }
        int h = t.getHour() % 12 == 0 ? 12 : t.getHour() % 12;
        return (t.getHour() < 12 ? "오전 " : "오후 ") + h + "시" + (t.getMinute() == 0 ? "" : " " + t.getMinute() + "분");
    }

    private static String cardTime(LocalTime t) {
        if (Schedule.TIME_UNSET.equals(t)) {
            return "시간 미정";
        }
        int h = t.getHour() % 12 == 0 ? 12 : t.getHour() % 12;
        return (t.getHour() < 12 ? "오전 " : "오후 ") + h + ":" + (t.getMinute() < 10 ? "0" : "") + t.getMinute();
    }

    private static String cardWhen(LocalDateTime t) {
        return t.format(CARD_DATE) + " " + cardTime(t.toLocalTime());
    }

    private static Map<String, Object> card(String kind, String action, List<Schedule> items, List<Schedule> conflicts,
            boolean undo) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("kind", kind);
        card.put("action", action);
        card.put("items", new ArrayList<>(items.stream().map(ScheduleVoice::item).toList()));
        card.put("conflicts", conflicts.stream().map(ScheduleVoice::item).toList());
        card.put("undo", undo);
        return card;
    }

    private static Map<String, Object> item(Schedule s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getScheduleId());
        m.put("title", s.getTitle());
        m.put("date", s.getStartAt().format(CARD_DATE));
        m.put("time", cardTime(s.getStartAt().toLocalTime()));
        m.put("status", s.getStatus() == null ? "PLANNED" : s.getStatus());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> itemsOf(Map<String, Object> card) {
        return (List<Map<String, Object>>) card.get("items");
    }

    private static Map<String, String> button(String label, String say) {
        return Map.of("label", label, "say", say);
    }

    private static Schedule copy(Schedule s) {
        Schedule c = new Schedule();
        c.setScheduleId(s.getScheduleId());
        c.setMemberId(s.getMemberId());
        c.setTitle(s.getTitle());
        c.setStartAt(s.getStartAt());
        c.setMemo(s.getMemo());
        c.setStatus(s.getStatus());
        c.setCreatedAt(s.getCreatedAt());
        return c;
    }
}
