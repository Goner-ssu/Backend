package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.goner.backend.PushUtil;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.goner.backend.ApiUtil.error;
import static com.goner.backend.ApiUtil.getString;
import static com.goner.backend.ApiUtil.parseBody;

public class PostponeFunction implements HttpFunction {
    private static final long VOTE_SECONDS = 5 * 60;
    private static final List<String> MINUTES = List.of("10", "20", "30");

    @Override
    public void service(HttpRequest request, HttpResponse response) throws Exception {
        response.setContentType("application/json; charset=utf-8");

        String uid = AuthUtil.verifyUid(request);
        if (uid == null) {
            error(response, 401, "unauthorized");
            return;
        }

        FirebaseConfig.init();
        Firestore db = FirestoreClient.getFirestore();
        String path = request.getPath();
        String method = request.getMethod();

        if (path.equals("/request") && method.equals("POST")) {
            requestPostpone(request, response, db, uid);
        } else {
            error(response, 404, "not_found");
        }
    }

    // 미루기 요청: 참여자, 약속 시간 전, 약속당 1번
    private void requestPostpone(HttpRequest request, HttpResponse response,
                                 Firestore db, String uid) throws Exception {
        JsonObject body = parseBody(request);
        if (body == null) {
            error(response, 400, "invalid_body");
            return;
        }
        String id = getString(body, "appointmentId");
        if (!id.matches("^[A-Za-z0-9]{1,40}$")) {
            error(response, 400, "invalid_id");
            return;
        }
        String minutesText = getString(body, "minutes");
        if (!MINUTES.contains(minutesText)) {
            error(response, 400, "invalid_minutes");
            return;
        }
        long minutes = Long.parseLong(minutesText);
        DocumentReference ref = db.collection("appointments").document(id);

        String result = db.runTransaction(tx -> {
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return "appointment_not_found";

            List<?> members = (List<?>) doc.get("participantUids");
            if (!members.contains(uid)) return "not_joined";

            Timestamp now = Timestamp.now();
            Timestamp appointmentTime = doc.getTimestamp("appointmentTime");
            if ("ENDED".equals(doc.getString("status"))
                    || appointmentTime.compareTo(now) <= 0) {
                return "postpone_closed";
            }
            if (doc.get("postpone") != null) return "already_postponed";

            // 5분 뒤와 약속 시간 중 빠른 쪽에 마감
            Timestamp expiresAt = plusSeconds(now, VOTE_SECONDS);
            if (appointmentTime.compareTo(expiresAt) < 0) {
                expiresAt = appointmentTime;
            }

            Map<String, Object> postpone = new HashMap<>();
            postpone.put("requesterUid", uid);
            postpone.put("minutes", minutes);
            postpone.put("createdAt", now);
            postpone.put("expiresAt", expiresAt);
            postpone.put("agreeUids", List.of(uid));
            postpone.put("rejectUids", List.of());

            Map<String, Object> updates = new HashMap<>();
            // 혼자인 약속은 바로 승인
            if (members.size() == 1) {
                postpone.put("status", "APPROVED");
                addDelay(doc, minutes, updates);
            } else {
                postpone.put("status", "PENDING");
            }
            updates.put("postpone", postpone);
            tx.update(ref, updates);
            return "ok";
        }).get();

        if (result.equals("appointment_not_found")) {
            error(response, 404, result);
            return;
        }
        if (!result.equals("ok")) {
            error(response, 409, result);
            return;
        }

        // 다른 참여자에게 알림. 실패해도 요청은 성공으로 처리
        try {
            DocumentSnapshot doc = ref.get().get();
            String nickname = db.collection("users").document(uid).get().get().getString("nickname");
            for (Object member : (List<?>) doc.get("participantUids")) {
                if (uid.equals(member)) continue;
                PushUtil.sendToUser(db, (String) member, "POSTPONE_REQUEST", id, "미루기 요청",
                        nickname + "님이 " + minutes + "분 미루기를 요청했어요");
            }
        } catch (Exception e) {
            System.out.println("[PUSH] 미루기 알림 실패: " + e.getMessage());
        }

        response.getWriter().write("{\"ok\":true}");
    }

    // 약속 시간과 종료 시간을 함께 미룸
    private static void addDelay(DocumentSnapshot doc, long minutes, Map<String, Object> updates) {
        updates.put("appointmentTime", plusSeconds(doc.getTimestamp("appointmentTime"), minutes * 60));
        updates.put("endTime", plusSeconds(doc.getTimestamp("endTime"), minutes * 60));
    }

    private static Timestamp plusSeconds(Timestamp time, long seconds) {
        return Timestamp.ofTimeSecondsAndNanos(time.getSeconds() + seconds, time.getNanos());
    }
}