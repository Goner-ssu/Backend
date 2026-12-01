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
import com.google.cloud.firestore.SetOptions;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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

        // 정기 정리는 로그인 대신 비밀 키로 확인
        if (request.getPath().equals("/cleanup") && request.getMethod().equals("POST")) {
            cleanup(request, response);
            return;
        }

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
        } else if (path.equals("/finish") && method.equals("POST")) {
            finish(request, response, db, uid);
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

        // 전원이 도착했으면 종료. 실패해도 도착은 성공으로 처리
        try {
            endAppointment(db, id);
        } catch (Exception e) {
            System.out.println("[ARRIVAL] 자동 종료 실패: " + e.getMessage());
        }

        response.getWriter().write(result.toString());
    }

    // 종료 요청: 참여자만. 이미 끝난 약속이면 위치 삭제를 다시 시도
    private void finish(HttpRequest request, HttpResponse response,
                        Firestore db, String uid) throws Exception {
        String id = readId(request, response);
        if (id == null) return;

        DocumentSnapshot doc = db.collection("appointments").document(id).get().get();
        if (!doc.exists()) {
            error(response, 404, "appointment_not_found");
            return;
        }
        if (!((List<?>) doc.get("participantUids")).contains(uid)) {
            error(response, 409, "not_joined");
            return;
        }
        if (!endAppointment(db, id)) {
            error(response, 409, "not_ended");
            return;
        }
        response.getWriter().write("{\"ok\":true}");
    }

    // 시간이 지났는데 안 끝난 약속을 모두 종료 (Cloud Scheduler가 호출)
    private void cleanup(HttpRequest request, HttpResponse response) throws Exception {
        String key = System.getenv("CLEANUP_KEY");
        String given = request.getFirstHeader("X-Cleanup-Key").orElse("");
        if (key == null || key.isEmpty() || !key.equals(given)) {
            error(response, 401, "unauthorized");
            return;
        }

        FirebaseConfig.init();
        Firestore db = FirestoreClient.getFirestore();

        int count = 0;
        for (QueryDocumentSnapshot doc : db.collection("appointments")
                .whereIn("status", List.of("WAITING", "CONFIRMED")).get().get().getDocuments()) {
            if (doc.getTimestamp("endTime").compareTo(Timestamp.now()) > 0) continue;
            // 하나가 실패해도 나머지는 계속 처리
            try {
                if (endAppointment(db, doc.getId())) count++;
            } catch (Exception e) {
                System.out.println("[CLEANUP] " + doc.getId() + " 종료 실패: " + e.getMessage());
            }
        }
        response.getWriter().write("{\"ok\":true,\"ended\":" + count + "}");
    }

    // 종료 조건이 되면 약속을 끝내고 위치 삭제. 아직이면 false
    static boolean endAppointment(Firestore db, String id) throws Exception {
        DocumentReference ref = db.collection("appointments").document(id);

        boolean ended = db.runTransaction(tx -> {
            DocumentSnapshot doc = tx.get(ref).get();
            List<QueryDocumentSnapshot> participants =
                    tx.get(ref.collection("participants")).get().getDocuments();
            if (!doc.exists()) return false;
            if ("ENDED".equals(doc.getString("status"))) return true;

            List<?> members = (List<?>) doc.get("participantUids");
            List<?> invited = (List<?>) doc.get("invitedUids");
            List<String> arrived = participants.stream()
                    .filter(p -> "ARRIVED".equals(p.getString("status")))
                    .map(p -> p.getId())
                    .collect(Collectors.toList());

            Timestamp now = Timestamp.now();
            Timestamp appointmentTime = doc.getTimestamp("appointmentTime");
            Timestamp endTime = doc.getTimestamp("endTime");
            boolean timeOver = endTime.compareTo(now) <= 0;
            // 응답 대기자가 있으면 약속 시간 전에는 끝내지 않음
            boolean allArrived = arrived.containsAll(members)
                    && (invited == null || invited.isEmpty()
                    || appointmentTime.compareTo(now) <= 0);
            if (!timeOver && !allArrived) return false;

            tx.update(ref, Map.of("status", "ENDED", "endedAt", now));
            // 도착하지 못한 참여자 기록
            long lateMinutes = (endTime.getSeconds() - appointmentTime.getSeconds()) / 60;
            for (Object member : members) {
                if (arrived.contains(member)) continue;
                tx.set(ref.collection("participants").document((String) member),
                        Map.of("status", "ABSENT", "lateMinutes", lateMinutes),
                        SetOptions.merge());
            }
            return true;
        }).get();

        if (ended) {
            Map<String, Object> updates = new HashMap<>();
            updates.put("locations/" + id, null);
            updates.put("members/" + id, null);
            updates.put("sharing/" + id, null);
            FirebaseDatabase.getInstance().getReference().updateChildrenAsync(updates).get();
        }
        return ended;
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