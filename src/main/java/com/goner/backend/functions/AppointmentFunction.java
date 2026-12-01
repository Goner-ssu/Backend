package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.goner.backend.LocationUtil;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.*;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.goner.backend.ApiUtil.error;
import static com.goner.backend.ApiUtil.getString;
import static com.goner.backend.ApiUtil.parseBody;
import com.goner.backend.PushUtil;

public class AppointmentFunction implements HttpFunction {
    private static final int TITLE_MAX = 20;
    private static final int PENALTY_MAX = 50;
    private static final int MEMBER_MAX = 8;
    private static final long END_AFTER_SECONDS = 60 * 60;
    private static final List<String> PENALTY_TYPES =
            List.of("MEAL","COFFEE","CUSTOM","NONE");
    private static final long LEAVE_DEADLINE_SECONDS = 60 * 60;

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

        if (path.equals("/create") && method.equals("POST")) {
            create(request, response, db, uid);
        } else if (path.equals("/join") && method.equals("POST")) {
            join(request, response, db, uid);
        } else if (path.equals("/decline") && method.equals("POST")) {
            decline(request, response, db, uid);
        } else if (path.equals("/leave") && method.equals("POST")) {
            leave(request, response, db, uid);
        } else if (path.equals("/list") && method.equals("GET")) {
            list(response, db, uid);
        } else if (path.equals("/detail") && method.equals("GET")) {
            detail(request, response, db, uid);
        } else if (path.equals("/update") && method.equals("POST")) {
            update(request, response, db, uid);
        } else if (path.equals("/delete") && method.equals("POST")) {
            delete(request, response, db, uid);
        } else {
            error(response, 404, "not_found");
        }
    }

    // 약속 만들기
    private void create(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        JsonObject body = parseBody(request);
        if (body == null) {
            error(response, 400, "invalid_body");
            return;
        }
        Map<String, Object> data = readFields(body, response);
        if (data == null) return;

        // 초대할 친구: 친구코드 배열 (없으면 혼자)
        List<String> invitedUids = new ArrayList<>();
        JsonElement invitees = body.get("invitees");
        if (invitees != null) {
            if (!invitees.isJsonArray() || invitees.getAsJsonArray().size() > MEMBER_MAX - 1) {
                error(response, 400, "invalid_invitees");
                return;
            }
            for (JsonElement e : invitees.getAsJsonArray()) {
                String code = e.isJsonPrimitive() ? e.getAsString() : "";
                if (!code.matches("^[a-z0-9]{4,16}$")) {
                    error(response, 400, "invalid_invitees");
                    return;
                }
                DocumentSnapshot codeDoc = db.collection("friendCodes")
                        .document(code).get().get();
                String friendUid = codeDoc.exists() ? codeDoc.getString("uid") : null;

                // 친구만 초대할 수 있음
                if (friendUid == null || !db.collection("users").document(uid)
                        .collection("friends").document(friendUid).get().get().exists()) {
                    error(response, 400, "not_friend");
                    return;
                }
                if (!invitedUids.contains(friendUid)) {
                    invitedUids.add(friendUid);
                }
            }
        }

        Timestamp now = Timestamp.now();
        data.put("hostUid", uid);
        data.put("status", invitedUids.isEmpty() ? "CONFIRMED" : "WAITING");
        data.put("participantUids", List.of(uid));   // 참여 확정
        data.put("invitedUids", invitedUids);        // 응답 대기
        data.put("createdAt", now);

        DocumentReference ref = db.collection("appointments").document();
        WriteBatch batch = db.batch();
        batch.set(ref, data);
        batch.set(ref.collection("participants").document(uid),
                Map.of("status", "JOINED", "joinedAt", now));
        for (String friendUid : invitedUids) {
            batch.set(ref.collection("participants").document(friendUid),
                    Map.of("status", "INVITED"));
        }
        batch.commit().get();

        // 초대 알림. 알림이 실패해도 약속 생성은 성공으로 처리
        for (String friendUid : invitedUids) {
            try {
                String nickname = db.collection("users").document(uid)
                        .get().get().getString("nickname");
                PushUtil.sendToUser(db, friendUid, "INVITE", ref.getId(),
                        "약속 초대", nickname + "님이 '" + data.get("title") + "' 약속에 초대했어요");
            } catch (Exception e) {
                System.out.println("[PUSH] 초대 알림 실패: " + e.getMessage());
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("appointmentId", ref.getId());
        response.getWriter().write(result.toString());
    }

    // 약속 내용 검사. 실패하면 에러를 보내고 null
    private Map<String, Object> readFields(JsonObject body,
                                           HttpResponse response) throws Exception {
        String title = getString(body, "title");
        if (title.isEmpty() || title.length() > TITLE_MAX) {
            error(response, 400, "invalid_title");
            return null;
        }

        String placeName = getString(body, "placeName");
        String placeAddress = getString(body, "placeAddress");
        Double lat = getNumber(body, "placeLat");
        Double lng = getNumber(body, "placeLng");
        if (placeName.isEmpty() || lat == null || lng == null
                || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
            error(response, 400, "invalid_place");
            return null;
        }

        Instant time;
        try {
            time = Instant.parse(getString(body, "appointmentTime"));
        } catch (DateTimeParseException e) {
            error(response, 400, "invalid_time");
            return null;
        }
        if (!time.isAfter(Instant.now())) {
            error(response, 400, "invalid_time");
            return null;
        }

        String penaltyType = getString(body, "penaltyType");
        String penaltyText = getString(body, "penaltyText");
        if (!PENALTY_TYPES.contains(penaltyType)
                || penaltyText.length() > PENALTY_MAX
                || (penaltyType.equals("CUSTOM") && penaltyText.isEmpty())) {
            error(response, 400, "invalid_penalty");
            return null;
        }
        // 직접 입력이 아니면 문구는 저장하지 않음
        if (!penaltyType.equals("CUSTOM")) {
            penaltyText = "";
        }

        Timestamp appointmentTime = Timestamp.ofTimeSecondsAndNanos(time.getEpochSecond(), 0);
        Timestamp endTime = Timestamp.ofTimeSecondsAndNanos(
                time.getEpochSecond() + END_AFTER_SECONDS, 0);

        Map<String, Object> data = new HashMap<>();
        data.put("title", title);
        data.put("placeName", placeName);
        data.put("placeAddress", placeAddress);
        data.put("placeLat", lat);
        data.put("placeLng", lng);
        data.put("appointmentTime", appointmentTime);
        data.put("originalTime", appointmentTime);
        data.put("endTime", endTime);
        data.put("penaltyType", penaltyType);
        data.put("penaltyText", penaltyText);
        return data;
    }

    // 참여: 초대받았거나 초대 링크로 온 사람
    private void join(HttpRequest request, HttpResponse response,
                      Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;

        String result = db.runTransaction(tx -> {
            DocumentReference ref = db.collection("appointments").document(id);
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return "appointment_not_found";

            List<?> members = (List<?>) doc.get("participantUids");
            List<?> invited = (List<?>) doc.get("invitedUids");
            if (members.contains(uid)) return "already_joined";
            if ("ENDED".equals(doc.getString("status"))
                    || doc.getTimestamp("appointmentTime").compareTo(Timestamp.now()) <= 0) {
                return "appointment_closed";
            }
            if (members.size() >= MEMBER_MAX) return "appointment_full";

            tx.update(ref, Map.of(
                    "participantUids", FieldValue.arrayUnion(uid),
                    "invitedUids", FieldValue.arrayRemove(uid),
                    "status", statusAfterResponse(invited, uid)));
            tx.set(ref.collection("participants").document(uid),
                    Map.of("status", "JOINED", "joinedAt", Timestamp.now()));
            return "ok";
        }).get();

        if (result.equals("ok")) {
            LocationUtil.sync(db.collection("appointments").document(id));
        }
        sendResult(response, result);
    }

    // 거절: 초대받은 사람만
    private void decline(HttpRequest request, HttpResponse response,
                         Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;

        String result = db.runTransaction(tx -> {
            DocumentReference ref = db.collection("appointments").document(id);
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return "appointment_not_found";

            List<?> invited = (List<?>) doc.get("invitedUids");
            if (!invited.contains(uid)) return "not_invited";
            if ("ENDED".equals(doc.getString("status"))) return "appointment_closed";

            tx.update(ref, Map.of(
                    "invitedUids", FieldValue.arrayRemove(uid),
                    "status", statusAfterResponse(invited, uid)));
            tx.set(ref.collection("participants").document(uid),
                    Map.of("status", "DECLINED"));
            return "ok";
        }).get();

        sendResult(response, result);
    }

    // 나가기: 방장 불가, 출발 전, 약속 1시간 전까지
    private void leave(HttpRequest request, HttpResponse response,
                       Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;

        String result = db.runTransaction(tx -> {
            DocumentReference ref = db.collection("appointments").document(id);
            DocumentReference myRef = ref.collection("participants").document(uid);
            DocumentSnapshot doc = tx.get(ref).get();
            DocumentSnapshot me = tx.get(myRef).get();
            if (!doc.exists()) return "appointment_not_found";

            List<?> members = (List<?>) doc.get("participantUids");
            if (!members.contains(uid)) return "not_joined";
            if (uid.equals(doc.getString("hostUid"))) return "host_cannot_leave";

            long deadline = doc.getTimestamp("appointmentTime").getSeconds()
                    - LEAVE_DEADLINE_SECONDS;
            if (me.get("departedAt") != null
                    || Timestamp.now().getSeconds() >= deadline) {
                return "leave_closed";
            }

            tx.update(ref, Map.of("participantUids", FieldValue.arrayRemove(uid)));
            tx.delete(myRef);
            return "ok";
        }).get();

        if (result.equals("ok")) {
            LocationUtil.sync(db.collection("appointments").document(id));
        }
        sendResult(response, result);
    }

    // 내가 응답한 뒤 대기자가 없으면 확정
    private static String statusAfterResponse(List<?> invited, String uid) {
        int waiting = invited.size() - (invited.contains(uid) ? 1 : 0);
        return waiting == 0 ? "CONFIRMED" : "WAITING";
    }

    // 본문에서 약속 ID 읽기. 실패하면 에러를 보내고 null
    private String readId(HttpRequest request, HttpResponse response) throws Exception {
        JsonObject body = parseBody(request);
        if (body == null) {
            error(response, 400, "invalid_body");
            return null;
        }
        String id = getString(body, "appointmentId");
        if (!id.matches("^[A-Za-z0-9]{1,40}$")) {
            error(response, 400, "invalid_id");
            return null;
        }
        return id;
    }

    private void sendResult(HttpResponse response, String result) throws Exception {
        if (result.equals("ok")) {
            response.getWriter().write("{\"ok\":true}");
        } else if (result.equals("appointment_not_found")) {
            error(response, 404, result);
        } else {
            error(response, 409, result);
        }
    }

    // 참여 중인 약속과 초대받은 약속
    private void list(HttpResponse response, Firestore db, String uid) throws Exception {
        JsonObject result = new JsonObject();
        result.add("appointments", findByMember(db, "participantUids", uid));
        result.add("invitations", findByMember(db, "invitedUids", uid));
        response.getWriter().write(result.toString());
    }

    // 배열 필드에 내 uid가 있는 약속을 시간순으로
    private JsonArray findByMember(Firestore db, String field, String uid) throws Exception {
        List<QueryDocumentSnapshot> docs = new ArrayList<>(db.collection("appointments")
                .whereArrayContains(field, uid).get().get().getDocuments());
        docs.sort((a, b) -> a.getTimestamp("appointmentTime")
                .compareTo(b.getTimestamp("appointmentTime")));

        JsonArray array = new JsonArray();
        for (QueryDocumentSnapshot doc : docs) {
            JsonObject item = toSummary(db, doc);
            item.addProperty("isHost", uid.equals(doc.getString("hostUid")));
            // 초대는 약속을 만들 때만 하므로 생성 시각이 초대받은 시각
            if (field.equals("invitedUids") && doc.getTimestamp("createdAt") != null) {
                item.addProperty("invitedAt", doc.getTimestamp("createdAt").toString());
            }
            array.add(item);
        }
        return array;
    }

    // 약속 기본 정보
    private JsonObject toSummary(Firestore db, DocumentSnapshot doc) throws Exception {
        List<?> members = (List<?>) doc.get("participantUids");
        List<?> invited = (List<?>) doc.get("invitedUids");

        JsonObject item = new JsonObject();
        item.addProperty("id", doc.getId());
        item.addProperty("title", doc.getString("title"));
        item.addProperty("placeName", doc.getString("placeName"));
        item.addProperty("appointmentTime", doc.getTimestamp("appointmentTime").toString());
        item.addProperty("status", doc.getString("status"));
        item.addProperty("memberCount", members.size());
        item.addProperty("waitingCount", invited.size());

        JsonArray memberList = new JsonArray();
        for (Object memberUid : members) {
            DocumentSnapshot user = db.collection("users")
                    .document((String) memberUid).get().get();

            JsonObject member = new JsonObject();
            member.addProperty("nickname", user.getString("nickname"));
            member.addProperty("friendCode", user.getString("friendCode"));
            memberList.add(member);
        }
        item.add("members", memberList);
        return item;
    }

    // 약속 상세. 초대 링크로 온 사람은 참여자 목록을 볼 수 없음
    private void detail(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        String id = request.getFirstQueryParameter("id").orElse("");
        if (!id.matches("^[A-Za-z0-9]{1,40}$")) {
            error(response, 400, "invalid_id");
            return;
        }
        DocumentReference ref = db.collection("appointments").document(id);
        DocumentSnapshot doc = ref.get().get();
        if (!doc.exists()) {
            error(response, 404, "appointment_not_found");
            return;
        }

        List<?> members = (List<?>) doc.get("participantUids");
        List<?> invited = (List<?>) doc.get("invitedUids");
        String myStatus = members.contains(uid) ? "JOINED"
                : invited.contains(uid) ? "INVITED" : "NONE";

        JsonObject result = toSummary(db,doc);
        result.addProperty("placeAddress", doc.getString("placeAddress"));
        result.addProperty("placeLat", doc.getDouble("placeLat"));
        result.addProperty("placeLng", doc.getDouble("placeLng"));
        result.addProperty("endTime", doc.getTimestamp("endTime").toString());
        result.addProperty("penaltyType", doc.getString("penaltyType"));
        result.addProperty("penaltyText", doc.getString("penaltyText"));
        result.addProperty("isHost", uid.equals(doc.getString("hostUid")));
        result.addProperty("myStatus", myStatus);

        JsonArray participants = new JsonArray();
        if (!myStatus.equals("NONE")) {
            for (QueryDocumentSnapshot p : ref.collection("participants")
                    .get().get().getDocuments()) {
                DocumentSnapshot user = db.collection("users")
                        .document(p.getId()).get().get();
                // 탈퇴한 사람의 남은 기록은 제외
                if (!user.exists()) continue;

                JsonObject item = new JsonObject();
                item.addProperty("nickname", user.getString("nickname"));
                item.addProperty("friendCode", user.getString("friendCode"));
                item.addProperty("status", p.getString("status"));
                item.addProperty("isHost", p.getId().equals(doc.getString("hostUid")));
                item.addProperty("isMe", p.getId().equals(uid));
                item.addProperty("uid", p.getId());
                // 도착 기록은 있는 값만 보냄
                if (p.contains("rank")) {
                    item.addProperty("rank", p.getLong("rank"));
                }
                if (p.contains("arrivedAt")) {
                    item.addProperty("arrivedAt", p.getTimestamp("arrivedAt").toString());
                }
                if (p.contains("lateMinutes")) {
                    item.addProperty("lateMinutes", p.getLong("lateMinutes"));
                }
                if (p.contains("departedAt")) {
                    item.addProperty("departedAt", p.getTimestamp("departedAt").toString());
                }
                participants.add(item);
            }
        }
        result.add("participants", participants);
        // 미루기 요청이 있으면 참여자에게만 보여줌
        if (members.contains(uid) && doc.get("postpone") != null) {
            result.add("postpone", toPostpone(db, doc, uid, members));
        }
        response.getWriter().write(result.toString());
    }

    // 미루기 투표 상태
    private JsonObject toPostpone(Firestore db, DocumentSnapshot doc, String uid,
                                  List<?> members) throws Exception {
        String status = doc.getString("postpone.status");
        Timestamp expiresAt = doc.getTimestamp("postpone.expiresAt");
        // 마감까지 전원 찬성이 없으면 부결
        if ("PENDING".equals(status) && expiresAt.compareTo(Timestamp.now()) <= 0) {
            status = "REJECTED";
        }

        String requesterUid = doc.getString("postpone.requesterUid");
        DocumentSnapshot requester = db.collection("users").document(requesterUid).get().get();
        List<?> agreeUids = (List<?>) doc.get("postpone.agreeUids");
        List<?> rejectUids = (List<?>) doc.get("postpone.rejectUids");
        String myVote = agreeUids.contains(uid) ? "AGREE"
                : rejectUids.contains(uid) ? "REJECT" : "NONE";

        JsonObject item = new JsonObject();
        item.addProperty("status", status);
        item.addProperty("minutes", doc.getLong("postpone.minutes"));
        item.addProperty("expiresAt", expiresAt.toString());
        item.addProperty("requesterNickname", requester.getString("nickname"));
        item.addProperty("isRequester", uid.equals(requesterUid));
        item.addProperty("myVote", myVote);
        item.addProperty("agreeCount", agreeUids.stream().filter(members::contains).count());
        item.add("agreeUids", toMemberArray(agreeUids, members));
        item.add("rejectUids", toMemberArray(rejectUids, members));
        return item;
    }

    // 현재 참여자의 uid만 배열로
    private static JsonArray toMemberArray(List<?> uids, List<?> members) {
        JsonArray array = new JsonArray();
        for (Object memberUid : uids) {
            if (members.contains(memberUid)) {
                array.add((String) memberUid);
            }
        }
        return array;
    }

    // 수정: 방장만, 약속 1시간 전까지
    private void update(HttpRequest request, HttpResponse response,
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
        Map<String, Object> data = readFields(body, response);
        if (data == null) return;

        String result = db.runTransaction(tx -> {
            DocumentReference ref = db.collection("appointments").document(id);
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return "appointment_not_found";
            if (!uid.equals(doc.getString("hostUid"))) return "not_host";
            if (isClosed(doc)) return "edit_closed";

            tx.update(ref, data);
            return "ok";
        }).get();

        if (result.equals("ok")) {
            LocationUtil.sync(db.collection("appointments").document(id));
        }
        sendResult(response, result);
    }

    // 삭제: 방장만, 약속 1시간 전까지. 참여자 문서도 함께 삭제
    private void delete(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;

        String result = db.runTransaction(tx -> {
            DocumentReference ref = db.collection("appointments").document(id);
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return "appointment_not_found";
            if (!uid.equals(doc.getString("hostUid"))) return "not_host";
            if (isClosed(doc)) return "edit_closed";

            List<QueryDocumentSnapshot> participants =
                    tx.get(ref.collection("participants")).get().getDocuments();
            for (QueryDocumentSnapshot p : participants) {
                tx.delete(p.getReference());
            }
            tx.delete(ref);
            return "ok";
        }).get();

        if (result.equals("ok")) {
            LocationUtil.removeAppointment(id);
        }
        sendResult(response, result);
    }

    // 끝났거나 약속 1시간 전이 지났는지
    private static boolean isClosed(DocumentSnapshot doc) {
        long deadline = doc.getTimestamp("appointmentTime").getSeconds()
                - LEAVE_DEADLINE_SECONDS;
        return "ENDED".equals(doc.getString("status"))
                || Timestamp.now().getSeconds() >= deadline;
    }

    // 숫자 값 꺼내기. 없거나 숫자가 아니면 null
    private static Double getNumber(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
        return e.getAsDouble();
    }
}