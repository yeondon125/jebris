package jebris.controller;

import java.io.IOException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jebris.dao.ScheduleDAO;
import jebris.dto.Member;
import jebris.dto.Schedule;
import jebris.service.AssistantService;
import jebris.util.H;
import jebris.util.Web;

/**
 * 메인 화면 왼쪽의 '다가오는 일정' (오늘부터 7일)
 *  GET  /api/today
 *  POST /api/today action=delete&id=번호               → 본인 일정 삭제
 *  POST /api/today action=status&id=번호&status=DONE   → 완료 체크 (PLANNED로 되돌리기도 가능)
 */
@WebServlet("/api/today")
public class TodayApiServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private final ScheduleDAO scheduleDAO = new ScheduleDAO();

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Member member = Web.member(req);
        LocalDate today = LocalDate.now(AssistantService.ZONE);
        try {
            List<Schedule> schedules = scheduleDAO.findBetween(member.getMemberId(),
                    today.atStartOfDay(), today.plusDays(8).atStartOfDay());
            List<Map<String, Object>> items = new ArrayList<>();
            for (Schedule s : schedules) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", s.getScheduleId());
                item.put("title", s.getTitle());
                item.put("memo", s.getMemo());
                item.put("date", H.date(s.getStartAt()));
                item.put("time", H.time(s.getStartAt()));
                item.put("start", s.getStartAt().toString());   // 알림 계산용 (yyyy-MM-ddTHH:mm[:ss])
                item.put("timeUnset", s.isTimeUnset());
                item.put("today", s.getStartAt().toLocalDate().equals(today));
                item.put("status", s.getStatus());
                item.put("overdue", s.isOverdue());
                items.add(item);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("items", items);
            Web.json(resp, 200, body);
        } catch (SQLException e) {
            e.printStackTrace();
            Web.json(resp, 500, Map.of("ok", false, "error", "일정을 불러오지 못했어요."));
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Member member = Web.member(req);
        long id = Web.paramLong(req, "id", 0);
        String action = Web.param(req, "action");
        String status = Web.param(req, "status");
        boolean statusChange = "status".equals(action) && ("DONE".equals(status) || "PLANNED".equals(status));
        if (id <= 0 || !("delete".equals(action) || statusChange)) {
            Web.json(resp, 400, Map.of("ok", false, "error", "잘못된 요청이에요."));
            return;
        }
        try {
            int changed = statusChange
                    ? scheduleDAO.updateStatus(member.getMemberId(), id, status)
                    : scheduleDAO.delete(member.getMemberId(), id);
            if (changed > 0) {
                Web.json(resp, 200, Map.of("ok", true));
            } else {
                Web.json(resp, 404, Map.of("ok", false, "error", "일정을 찾지 못했어요. 이미 삭제됐을 수 있어요."));
            }
        } catch (SQLException e) {
            e.printStackTrace();
            Web.json(resp, 500, Map.of("ok", false, "error", "일정을 바꾸지 못했어요. 잠시 후 다시 시도해 주세요."));
        }
    }
}
