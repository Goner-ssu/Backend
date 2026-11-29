package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.WriteBatch;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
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

public class AppointmentFunction implements HttpFunction {
    private static final int TITLE_MAX = 20;
    private static final int PENALTY_MAX = 50;
    private static final int MEMBER_MAX = 8;
    private static final long END_AFTER_SECONDS = 60 * 60;
    private static final List<String> PENALTY_TYPES =
            List.of("MEAL","COFFEE","CUSTOM","NONE");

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

        String title = getString(body, "title");
        if (title.isEmpty() || title.length() > TITLE_MAX) {
            error(response, 400, "invalid_title");
            return;
        }

        String placeName = getString(body, "placeName");
        String placeAddress = getString(body, "placeAddress");
        Double lat = getNumber(body, "placeLat");
        Double lng = getNumber(body, "placeLng");
        if (placeName.isEmpty() || lat == null || lng == null
                || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
            error(response, 400, "invalid_place");
            return;
        }

        Instant time;
        try {
            time = Instant.parse(getString(body, "appointmentTime"));
        } catch (DateTimeParseException e) {
            error(response, 400, "invalid_time");
            return;
        }
        if (!time.isAfter(Instant.now())) {
            error(response, 400, "invalid_time");
            return;
        }

        String penaltyType = getString(body, "penaltyType");
        String penaltyText = getString(body, "penaltyText");
        if (!PENALTY_TYPES.contains(penaltyType)
                || penaltyText.length() > PENALTY_MAX
                || (penaltyType.equals("CUSTOM") && penaltyText.isEmpty())) {
            error(response, 400, "invalid_penalty");
            return;
        }
        // 직접 입력이 아니면 문구는 저장하지 않음
        if (!penaltyType.equals("CUSTOM")) {
            penaltyText = "";
        }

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

        Timestamp appointmentTime = Timestamp.ofTimeSecondsAndNanos(time.getEpochSecond(), 0);
        Timestamp endTime = Timestamp.ofTimeSecondsAndNanos(
                time.getEpochSecond() + END_AFTER_SECONDS, 0);
        Timestamp now = Timestamp.now();

        Map<String, Object> data = new HashMap<>();
        data.put("hostUid", uid);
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
        data.put("status", "WAITING");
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

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("appointmentId", ref.getId());
        response.getWriter().write(result.toString());
    }

    // 숫자 값 꺼내기. 없거나 숫자가 아니면 null
    private static Double getNumber(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
        return e.getAsDouble();
    }
}