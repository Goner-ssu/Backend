package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.firebase.database.FirebaseDatabase;
import com.google.gson.JsonObject;

import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.goner.backend.ApiUtil.error;
import static com.goner.backend.ApiUtil.getString;
import static com.goner.backend.ApiUtil.parseBody;

public class ArrivalFunction implements HttpFunction {
    private static final long DEPART_BEFORE_SECONDS = 2 * 60 * 60;
    private static final double ARRIVE_METERS = 100;
    private static final double MAX_ACCURACY = 50;
    private static final long MAX_LOCATION_AGE_MS = 30 * 1000;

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

        if (path.equals("/depart") && method.equals("POST")) {
            depart(request, response, db, uid);
        } else if (path.equals("/arrive") && method.equals("POST")) {
            arrive(request, response, db, uid);
        } else {
            error(response, 404, "not_found");
        }
    }

    // 출발: 약속 2시간 전부터 종료 전까지. 다시 호출해도 됨
    private void depart(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;
        DocumentReference ref = db.collection("appointments").document(id);

        String result = db.runTransaction(tx -> {
            DocumentReference myRef = ref.collection("participants").document(uid);
            DocumentSnapshot doc = tx.get(ref).get();
            DocumentSnapshot me = tx.get(myRef).get();
            if (!doc.exists()) return "appointment_not_found";

            List<?> members = (List<?>) doc.get("participantUids");
            if (!members.contains(uid)) return "not_joined";

            Timestamp now = Timestamp.now();
            if ("ENDED".equals(doc.getString("status"))
                    || doc.getTimestamp("endTime").compareTo(now) <= 0) {
                return "appointment_closed";
            }
            if (now.getSeconds() < doc.getTimestamp("appointmentTime").getSeconds()
                    - DEPART_BEFORE_SECONDS) {
                return "too_early";
            }
            if ("ARRIVED".equals(me.getString("status"))) return "already_arrived";

            // 처음 출발한 시각은 유지
            if (me.get("departedAt") == null) {
                tx.update(myRef, Map.of("status", "DEPARTED", "departedAt", now));
            }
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

        DocumentSnapshot doc = ref.get().get();
        long shareUntil = doc.getTimestamp("endTime").getSeconds() * 1000;

        // 참여자 전원에게 읽기 권한, 출발한 본인에게 쓰기 권한
        Map<String, Object> members = new HashMap<>();
        for (Object member : (List<?>) doc.get("participantUids")) {
            members.put((String) member, true);
        }
        Map<String, Object> updates = new HashMap<>();
        updates.put("members/" + id, members);
        updates.put("sharing/" + id + "/" + uid, shareUntil);
        FirebaseDatabase.getInstance().getReference().updateChildrenAsync(updates).get();

        JsonObject json = new JsonObject();
        json.addProperty("ok", true);
        json.addProperty("shareUntil", shareUntil);
        response.getWriter().write(json.toString());
    }

    // 도착: 저장된 내 위치로 100m 이내인지 확인
    private void arrive(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;
        DocumentReference ref = db.collection("appointments").document(id);
        DocumentReference myRef = ref.collection("participants").document(uid);

        DocumentSnapshot doc = ref.get().get();
        if (!doc.exists()) {
            error(response, 404, "appointment_not_found");
            return;
        }
        String problem = checkArrive(doc, myRef.get().get(), uid);
        if (problem != null) {
            error(response, 409, problem);
            return;
        }

        // 요청 본문이 아니라 RTDB에 저장된 위치를 사용
        DataSnapshot location = readOnce(FirebaseDatabase.getInstance()
                .getReference("locations/" + id + "/" + uid));
        if (!location.exists()) {
            error(response, 409, "no_location");
            return;
        }
        double lat = getDouble(location, "lat");
        double lng = getDouble(location, "lng");
        double accuracy = getDouble(location, "accuracy");
        long updatedAt = (long) getDouble(location, "updatedAt");

        if (System.currentTimeMillis() - updatedAt > MAX_LOCATION_AGE_MS) {
            error(response, 409, "stale_location");
            return;
        }
        if (accuracy > MAX_ACCURACY) {
            error(response, 409, "low_accuracy");
            return;
        }
        if (distance(lat, lng, doc.getDouble("placeLat"), doc.getDouble("placeLng")) > ARRIVE_METERS) {
            error(response, 409, "too_far");
            return;
        }

        // 순위가 겹치지 않게 트랜잭션에서 기록
        JsonObject result = db.runTransaction(tx -> {
            DocumentSnapshot latest = tx.get(ref).get();
            DocumentSnapshot me = tx.get(myRef).get();
            List<QueryDocumentSnapshot> participants =
                    tx.get(ref.collection("participants")).get().getDocuments();

            JsonObject json = new JsonObject();
            String reason = checkArrive(latest, me, uid);
            if (reason != null) {
                json.addProperty("error", reason);
                return json;
            }

            long rank = participants.stream()
                    .filter(p -> "ARRIVED".equals(p.getString("status")))
                    .count() + 1;
            Timestamp now = Timestamp.now();
            long lateSeconds = now.getSeconds() - latest.getTimestamp("appointmentTime").getSeconds();
            // 1초라도 늦으면 1분으로 올림
            long lateMinutes = lateSeconds > 0 ? (lateSeconds + 59) / 60 : 0;

            tx.update(myRef, Map.of("status", "ARRIVED", "arrivedAt", now,
                    "rank", rank, "lateMinutes", lateMinutes));

            json.addProperty("ok", true);
            json.addProperty("arrivedAt", now.toString());
            json.addProperty("rank", rank);
            json.addProperty("lateMinutes", lateMinutes);
            return json;
        }).get();

        if (result.has("error")) {
            error(response, 409, result.get("error").getAsString());
            return;
        }

        // 도착하면 내 위치를 지우고 더 쓰지 못하게 함
        Map<String, Object> updates = new HashMap<>();
        updates.put("locations/" + id + "/" + uid, null);
        updates.put("sharing/" + id + "/" + uid, null);
        FirebaseDatabase.getInstance().getReference().updateChildrenAsync(updates).get();

        response.getWriter().write(result.toString());
    }

    // 도착할 수 없는 이유. 가능하면 null
    private static String checkArrive(DocumentSnapshot doc, DocumentSnapshot me, String uid) {
        List<?> members = (List<?>) doc.get("participantUids");
        if (!members.contains(uid)) return "not_joined";
        if ("ENDED".equals(doc.getString("status"))
                || doc.getTimestamp("endTime").compareTo(Timestamp.now()) <= 0) {
            return "appointment_closed";
        }
        if ("ARRIVED".equals(me.getString("status"))) return "already_arrived";
        if (me.get("departedAt") == null) return "not_departed";
        return null;
    }

    // RTDB 값을 한 번 읽기. 10초 안에 응답이 없으면 실패
    private static DataSnapshot readOnce(DatabaseReference ref) throws Exception {
        CompletableFuture<DataSnapshot> future = new CompletableFuture<>();
        ref.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                future.complete(snapshot);
            }

            @Override
            public void onCancelled(DatabaseError error) {
                future.completeExceptionally(error.toException());
            }
        });
        return future.get(10, TimeUnit.SECONDS);
    }

    private static double getDouble(DataSnapshot snapshot, String key) {
        return ((Number) snapshot.child(key).getValue()).doubleValue();
    }

    // 두 좌표 사이의 거리(m), 하버사인 공식
    private static double distance(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 6371000 * 2 * Math.asin(Math.sqrt(a));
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
}