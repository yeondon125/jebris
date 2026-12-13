package jebris.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jebris.dao.ChatLogDAO;
import jebris.dao.ScheduleDAO;
import jebris.dto.ChatLog;
import jebris.dto.Member;
import jebris.dto.Schedule;

/**
 * 말로 하는 일정 수정·취소·완료, 재질문, 저장 전 확인, 되돌리기, 중복·충돌 (SCHED-01).
 * 기준 시각 2026-12-14(월) 10:00. 합성 데이터만 쓴다.
 */
public class ScheduleVoiceTest {

    private static final long MEMBER = 7;

    public static void main(String[] args) throws Exception {
        moveAndUndo();
        cancelAndUndo();
        ambiguousAsksAndChooses();
        completeAndShift();
        vagueAddConfirms();
        missingTimeSavesUnset();
        vagueAnswers();
        duplicateAndConflict();
        notACommand();
        pendingExpires();
        queryByRule();
        System.out.println("ScheduleVoiceTest passed");
    }

    static void moveAndUndo() {
        Fixture f = new Fixture();
        Schedule soccer = f.add("축구", 2026, 12, 18, 18, 0);
        AssistantReply r = f.say("금요일 축구를 8시로 옮겨줘");
        check("update_schedule".equals(r.getIntent()) && r.isScheduleChanged(), "move intent");
        check(soccer.getStartAt().equals(LocalDateTime.of(2026, 12, 18, 20, 0)), "bare 8 o'clock keeps evening: " + soccer.getStartAt());
        check(r.getAnswer().contains("오후 8시"), "move answer says the new time");
        Map<String, Object> card = r.getScheduleCard();
        check("result".equals(card.get("kind")) && Boolean.TRUE.equals(card.get("undo")), "result card with undo");
        check(item(card, 0).get("before").toString().contains("오후 6:00"), "card shows the old time");
        check(f.modelCalls == 0, "move never calls the model");

        AssistantReply u = f.say("되돌리기");
        check("undo_schedule".equals(u.getIntent()) && u.isScheduleChanged(), "undo intent");
        check(soccer.getStartAt().equals(LocalDateTime.of(2026, 12, 18, 18, 0)), "undo restores the time");
        check(f.say("되돌리기").getAnswer().contains("되돌릴 일정 작업이 없어요"), "undo only once");

        f.say("축구를 다음 주 토요일 오후 3시로 바꿔줘");
        check(soccer.getStartAt().equals(LocalDateTime.of(2026, 12, 26, 15, 0)), "move to date and time");
        AssistantReply past = f.say("축구를 오늘 오전 8시로 옮겨줘");
        check(past.getAnswer().contains("지난 시간") && !past.isScheduleChanged(), "cannot move into the past");
        check(f.modelCalls == 0, "no model calls for rule commands");
    }

    static void cancelAndUndo() {
        Fixture f = new Fixture();
        Schedule clinic = f.add("병원", 2026, 12, 15, 14, 0);
        f.add("병원", 2026, 12, 22, 14, 0);
        AssistantReply r = f.say("내일 병원 일정 취소해줘");
        check("cancel_schedule".equals(r.getIntent()) && "CANCELED".equals(clinic.getStatus()), "cancel tomorrow's clinic only");
        check(f.say("방금 거 되돌려줘").isScheduleChanged() && "PLANNED".equals(clinic.getStatus()), "undo cancel");
    }

    static void ambiguousAsksAndChooses() {
        Fixture f = new Fixture();
        Schedule math = f.add("수학 학원", 2026, 12, 16, 16, 0);
        Schedule piano = f.add("피아노", 2026, 12, 16, 19, 0);
        AssistantReply ask = f.say("모레 일정 취소해줘");
        check(!ask.isScheduleChanged() && "choose".equals(ask.getScheduleCard().get("kind")), "two candidates ask first");
        check(items(ask.getScheduleCard()).size() == 2 && "2번".equals(item(ask.getScheduleCard(), 1).get("say")), "numbered choices");
        check("PLANNED".equals(math.getStatus()) && "PLANNED".equals(piano.getStatus()), "nothing changed before choosing");
        f.say("10시로 해줘");
        check("PLANNED".equals(math.getStatus()) && "PLANNED".equals(piano.getStatus()), "10시 is not choice 1");
        f.say("모레 일정 취소해줘");
        AssistantReply chosen = f.say("2번");
        check(chosen.isScheduleChanged() && "CANCELED".equals(piano.getStatus()) && "PLANNED".equals(math.getStatus()), "choose second");

        Schedule homework = f.add("수학 숙제", 2026, 12, 16, 21, 0);
        f.say("모레 일정 완료했어");
        AssistantReply keep = f.say("아니, 그대로 둬");
        check(!keep.isScheduleChanged() && "PLANNED".equals(math.getStatus()), "declining keeps schedules");

        f.say("모레 일정 완료했어");
        f.say("수학 학원 거");
        check("DONE".equals(math.getStatus()) && "PLANNED".equals(homework.getStatus()), "choose by best name match");
        check(f.modelCalls == 1, "only the unrelated 10시 sentence reached the model");
    }

    static void completeAndShift() {
        Fixture f = new Fixture();
        Schedule hw = f.add("과제 제출", 2026, 12, 14, 9, 0);
        check(f.say("과제 제출 끝냈어").isScheduleChanged() && "DONE".equals(hw.getStatus()), "complete today's homework");
        Schedule study = f.add("스터디", 2026, 12, 17, 19, 0);
        f.say("스터디 1시간 미뤄줘");
        check(study.getStartAt().equals(LocalDateTime.of(2026, 12, 17, 20, 0)), "shift later by an hour");
        f.say("스터디 30분 당겨줘");
        check(study.getStartAt().equals(LocalDateTime.of(2026, 12, 17, 19, 30)), "shift earlier by 30 minutes");
    }

    static void vagueAddConfirms() {
        Fixture f = new Fixture();
        f.modelReply = add("치과 예약", "2026-12-21 09:00");
        AssistantReply ask = f.say("다음 주쯤 치과 예약 잡아줘");
        check("confirm_schedule".equals(ask.getIntent()) && !ask.isScheduleChanged() && f.rows.isEmpty(), "vague add waits");
        check("confirm".equals(ask.getScheduleCard().get("kind")), "confirm card");
        AssistantReply yes = f.say("응, 저장해");
        check(yes.isScheduleChanged() && f.rows.size() == 1 && "add_schedule".equals(yes.getIntent()), "yes saves");
        check(f.modelCalls == 1, "confirmation does not call the model again");
        check(f.say("되돌리기").isScheduleChanged() && f.rows.isEmpty(), "undo deletes the new schedule");
    }

    static void missingTimeSavesUnset() {
        Fixture f = new Fixture();
        // 모델이 09:00을 지어내도 사용자가 시각을 말하지 않았으면 시간 미정으로 저장한다
        f.modelReply = add("축구", "2026-12-18 09:00");
        AssistantReply r = f.say("금요일 축구 등록해줘");
        check(r.isScheduleChanged() && f.rows.size() == 1, "no time saves right away");
        Schedule soccer = f.rows.get(0);
        check(soccer.isTimeUnset() && soccer.getStartAt().toLocalDate().equals(LocalDate.of(2026, 12, 18)),
                "saved as time unset: " + soccer.getStartAt());
        check(r.getAnswer().contains("미정") && !r.getAnswer().contains("9시"), "answer says time is unset: " + r.getAnswer());
        check("시간 미정".equals(item(r.getScheduleCard(), 0).get("time")), "card shows time unset");
        check("시간 미정".equals(jebris.util.H.time(soccer.getStartAt())), "pages show time unset");
        check(AssistantService.parseDateTime("2026-12-19").toLocalTime().equals(Schedule.TIME_UNSET), "date-only model output is unset");

        f.add("스터디", 2026, 12, 18, 23, 0);
        f.modelReply = add("영화", "2026-12-18 09:00");
        AssistantReply movie = f.say("금요일 영화 보기 등록해줘");
        check(((List<?>) movie.getScheduleCard().get("conflicts")).isEmpty(), "unset never conflicts");
        check(f.say("금요일 11시 일정 취소해줘").isScheduleChanged() && soccer.isTimeUnset() && "PLANNED".equals(soccer.getStatus()),
                "a spoken time never matches an unset schedule");

        AssistantReply shift = f.say("축구 1시간 미뤄줘");
        check(!shift.isScheduleChanged() && shift.getAnswer().contains("미정") && soccer.isTimeUnset(), "cannot shift an unset time");
        f.say("축구를 토요일로 옮겨줘");
        check(soccer.isTimeUnset() && soccer.getStartAt().getDayOfMonth() == 19, "moving the date keeps time unset");
        f.say("축구를 오후 8시로 옮겨줘");
        check(soccer.getStartAt().equals(LocalDateTime.of(2026, 12, 19, 20, 0)), "setting a time fixes it: " + soccer.getStartAt());
    }

    static void vagueAnswers() {
        Fixture f = new Fixture();
        f.modelReply = add("도서관 가기", "2026-12-21 09:00");
        check(!f.say("다음 주쯤 도서관 가기 등록해줘").isScheduleChanged(), "vague date asks first");
        AssistantReply r = f.say("오후 3시");
        check(r.isScheduleChanged() && f.rows.get(0).getStartAt().equals(LocalDateTime.of(2026, 12, 21, 15, 0)), "answering a time saves it");

        f.modelReply = add("체육관", "2026-12-22 09:00");
        f.say("다음 주쯤 체육관 가기 등록해줘");
        f.modelReply = "{\"intent\":\"chat\",\"answer\":\"합성 답변이에요.\"}";
        f.say("어제 뭐 했더라");
        check(f.rows.size() == 1, "a sentence starting with 어 is not a yes");

        f.modelReply = add("서점", "2026-12-22 09:00");
        f.say("다음 주쯤 서점 가기 등록해줘");
        check(!f.say("아니").isScheduleChanged() && f.rows.size() == 1, "no keeps it unsaved");
    }

    static void duplicateAndConflict() {
        Fixture f = new Fixture();
        f.add("축구", 2026, 12, 18, 18, 0);
        f.modelReply = add("축구", "2026-12-18 18:00");
        AssistantReply dup = f.say("금요일 저녁 6시 축구 등록해줘");
        check(Boolean.TRUE.equals(dup.getScheduleCard().get("duplicate")) && f.rows.size() == 1, "duplicate asks first");
        f.say("아니, 저장하지 마");
        check(f.rows.size() == 1, "duplicate not saved");

        f.modelReply = add("스터디", "2026-12-18 18:30");
        AssistantReply clash = f.say("금요일 저녁 6시 반 스터디 등록해줘");
        check(clash.isScheduleChanged() && f.rows.size() == 2, "conflict still saves");
        check(clash.getAnswer().contains("같은 시간대") && clash.getAnswer().contains("축구"), "conflict is spoken");
        check(((List<?>) clash.getScheduleCard().get("conflicts")).size() == 1, "conflict on the card");

        Schedule late = f.add("저녁 약속", 2026, 12, 18, 21, 0);
        AssistantReply moved = f.say("저녁 약속을 6시로 옮겨줘");
        check(late.getStartAt().getHour() == 18 && moved.getAnswer().contains("같은 시간대"), "move warns about overlap");
    }

    static void notACommand() {
        Fixture f = new Fixture();
        f.add("축구", 2026, 12, 18, 18, 0);
        f.say("이 문장 좀 바꿔줘");
        f.say("내일 축구 취소됐어?");
        f.say("주문 취소 방법 알려줘");
        check(f.modelCalls == 3, "non-commands and questions go to the model");
        f.say("축구 일정 바꿔줘");
        check(f.modelCalls == 4, "move without a new time goes to the model");
    }

    static void queryByRule() {
        Fixture f = new Fixture();   // 기준 2026-12-14(월) 10:00
        f.add("축구", 2026, 12, 15, 18, 0);
        Schedule clinic = f.add("병원", 2026, 12, 15, 9, 0);
        f.add("영화", 2026, 12, 15, 0, 0).setStartAt(Schedule.unsetOn(LocalDate.of(2026, 12, 15)));
        f.add("스터디", 2026, 12, 18, 19, 0);
        f.add("발표", 2026, 12, 21, 14, 0);

        AssistantReply r = f.say("내일 일정 뭐 있어?");
        check("query_schedule".equals(r.getIntent()) && !r.isScheduleChanged(), "query intent");
        check(r.getAnswer().startsWith("내일 일정은 3개예요.") && r.getAnswer().indexOf("병원") < r.getAnswer().indexOf("축구")
                && r.getAnswer().contains("시간 미정 영화"), "lists tomorrow in order: " + r.getAnswer());
        check("list".equals(r.getScheduleCard().get("kind")) && items(r.getScheduleCard()).size() == 3, "list card");

        clinic.setStatus("DONE");
        check(f.say("내일 뭐 있어").getAnswer().contains("완료한 일정은 1개"), "done ones are counted apart");
        check(f.say("이번 주 일정 알려줘").getAnswer().contains("18일 금요일 오후 7시 스터디"), "week lists with days");
        check(f.say("오늘 할 일 정리해줘").getAnswer().equals("오늘은 예정된 일정이 없어요."), "no schedule today");
        check(f.say("다음 주 일정 확인해줘").getAnswer().contains("발표"), "next week");
        check(f.modelCalls == 0, "date queries never call the model");

        f.say("오늘 기분 어때?");
        f.say("주말에 뭐 할까?");
        f.say("어제 일정 뭐였어?");
        f.say("금요일 7시에 회의 일정 추가해줘");
        check(f.modelCalls == 4, "chat, past days and adds still go to the model");
    }

    static void pendingExpires() {
        Fixture f = new Fixture();
        Schedule a = f.add("영어", 2026, 12, 16, 10, 0);
        f.add("수학", 2026, 12, 16, 11, 0);
        f.say("모레 일정 취소해줘");
        f.now = f.now.plusMinutes(ScheduleVoice.PENDING_MINUTES + 1);
        f.say("1번");
        check("PLANNED".equals(a.getStatus()) && f.modelCalls == 1, "expired question is dropped");
    }

    // ------------------------------------------------------------------ 테스트 도구

    private static String add(String title, String startAt) {
        return "{\"intent\":\"add_schedule\",\"answer\":\"일정을 저장했어요.\",\"schedule\":{\"title\":\"" + title
                + "\",\"start_at\":\"" + startAt + "\"}}";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> card) {
        return (List<Map<String, Object>>) card.get("items");
    }

    private static Map<String, Object> item(Map<String, Object> card, int i) {
        return items(card).get(i);
    }

    static final class Fixture {
        final List<Schedule> rows = new ArrayList<>();
        final List<ChatLog> history = new ArrayList<>();
        int modelCalls;
        String modelReply = "{\"intent\":\"chat\",\"answer\":\"합성 답변이에요.\"}";
        List<Map<String, Object>> lastMessages = List.of();
        LocalDateTime now = LocalDateTime.of(2026, 12, 14, 10, 0);
        private long nextId = 1;
        final Member member = new Member();
        final AssistantService assistant;

        Fixture() {
            member.setMemberId(MEMBER);
            member.setMemberName("합성 회원");
            ScheduleDAO dao = new ScheduleDAO() {
                @Override public long insert(Schedule s) {
                    check(s.getMemberId() == MEMBER, "insert owner");
                    s.setScheduleId(nextId++);
                    rows.add(s);
                    return s.getScheduleId();
                }
                @Override public List<Schedule> findBetween(long id, LocalDateTime from, LocalDateTime to) {
                    check(id == MEMBER, "read owner");
                    return rows.stream().filter(s -> !"CANCELED".equals(s.getStatus())
                            && !s.getStartAt().isBefore(from) && s.getStartAt().isBefore(to))
                            .sorted(java.util.Comparator.comparing(Schedule::getStartAt)).map(Fixture::copy).toList();
                }
                @Override public Schedule findById(long id, long scheduleId) {
                    check(id == MEMBER, "find owner");
                    return rows.stream().filter(s -> s.getScheduleId() == scheduleId).map(Fixture::copy).findFirst().orElse(null);
                }
                @Override public int update(Schedule s) {
                    check(s.getMemberId() == MEMBER, "update owner");
                    Schedule row = row(s.getScheduleId());
                    if (row == null) return 0;
                    row.setTitle(s.getTitle()); row.setStartAt(s.getStartAt()); row.setMemo(s.getMemo()); row.setStatus(s.getStatus());
                    return 1;
                }
                @Override public int updateStatus(long id, long scheduleId, String status) {
                    check(id == MEMBER, "status owner");
                    Schedule row = row(scheduleId);
                    if (row == null) return 0;
                    row.setStatus(status);
                    return 1;
                }
                @Override public int delete(long id, long scheduleId) {
                    check(id == MEMBER, "delete owner");
                    return rows.removeIf(s -> s.getScheduleId() == scheduleId) ? 1 : 0;
                }
            };
            JebService model = new JebService() {
                @Override public String chat(List<Map<String, Object>> messages, int maxTokens) {
                    modelCalls++;
                    lastMessages = messages;
                    return modelReply;
                }
                @Override public byte[] speak(String text, String voice) {
                    throw new AssertionError("voice is off in these tests");
                }
            };
            ChatLogDAO chat = new ChatLogDAO() {
                @Override public List<ChatLog> findRecent(long id, int count) {
                    return List.copyOf(history);
                }
                @Override public long insert(ChatLog log) {
                    history.add(log);
                    return history.size();
                }
            };
            assistant = new AssistantService(model, dao, chat) {
                @Override LocalDateTime now() {
                    return now;
                }
            };
        }

        AssistantReply say(String text) {
            AssistantReply r = assistant.handle(member, text, false);
            check(r.isOk(), "reply ok: " + text);
            return r;
        }

        Schedule add(String title, int y, int mo, int d, int h, int mi) {
            Schedule s = new Schedule();
            s.setScheduleId(nextId++);
            s.setMemberId(MEMBER);
            s.setTitle(title);
            s.setStartAt(LocalDateTime.of(y, mo, d, h, mi));
            s.setStatus("PLANNED");
            rows.add(s);
            return s;
        }

        private Schedule row(long id) {
            return rows.stream().filter(s -> s.getScheduleId() == id).findFirst().orElse(null);
        }

        private static Schedule copy(Schedule s) {
            Schedule c = new Schedule();
            c.setScheduleId(s.getScheduleId()); c.setMemberId(s.getMemberId()); c.setTitle(s.getTitle());
            c.setStartAt(s.getStartAt()); c.setMemo(s.getMemo()); c.setStatus(s.getStatus());
            return c;
        }
    }

    static void check(boolean condition, String reason) {
        if (!condition) {
            throw new AssertionError(reason);
        }
    }
}
