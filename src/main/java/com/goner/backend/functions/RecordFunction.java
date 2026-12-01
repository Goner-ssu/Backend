package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

import static com.goner.backend.ApiUtil.error;

public class RecordFunction implements HttpFunction {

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

        if (request.getPath().equals("/list") && request.getMethod().equals("GET")) {
            list(response, db, uid);
        } else {
            error(response, 404, "not_found");
        }
    }

    // 끝난 약속 목록과 내 지각 통계
    private void list(HttpResponse response, Firestore db, String uid) throws Exception {
        List<QueryDocumentSnapshot> docs = new ArrayList<>(db.collection("appointments")
                .whereArrayContains("participantUids", uid).get().get().getDocuments());
        // 최근 약속부터
        docs.sort((a, b) -> b.getTimestamp("appointmentTime")
                .compareTo(a.getTimestamp("appointmentTime")));

        JsonArray records = new JsonArray();
        int lateCount = 0;
        long totalLateMinutes = 0;

        for (QueryDocumentSnapshot doc : docs) {
            if (!finishIfOver(db, doc)) continue;

            DocumentSnapshot me = doc.getReference()
                    .collection("participants").document(uid).get().get();

            JsonObject item = new JsonObject();
            item.addProperty("appointmentId", doc.getId());
            item.addProperty("title", doc.getString("title"));
            item.addProperty("placeName", doc.getString("placeName"));
            item.addProperty("appointmentTime", doc.getTimestamp("appointmentTime").toString());
            item.addProperty("memberCount", ((List<?>) doc.get("participantUids")).size());
            item.addProperty("penaltyType", doc.getString("penaltyType"));
            item.addProperty("penaltyText", doc.getString("penaltyText"));
            item.addProperty("status", me.getString("status"));
            if (me.contains("rank")) {
                item.addProperty("rank", me.getLong("rank"));
            }
            if (me.contains("lateMinutes")) {
                long late = me.getLong("lateMinutes");
                item.addProperty("lateMinutes", late);
                if (late > 0) {
                    lateCount++;
                    totalLateMinutes += late;
                }
            }
            records.add(item);
        }

        JsonObject summary = new JsonObject();
        summary.addProperty("totalCount", records.size());
        summary.addProperty("lateCount", lateCount);
        summary.addProperty("totalLateMinutes", totalLateMinutes);

        JsonObject result = new JsonObject();
        result.add("summary", summary);
        result.add("records", records);
        response.getWriter().write(result.toString());
    }

    // 끝난 약속이면 true. 시간이 지났는데 안 끝난 약속은 여기서 종료 처리
    private boolean finishIfOver(Firestore db, DocumentSnapshot doc) {
        if ("ENDED".equals(doc.getString("status"))) return true;
        if (doc.getTimestamp("endTime").compareTo(Timestamp.now()) > 0) return false;
        try {
            ArrivalFunction.endAppointment(db, doc.getId());
        } catch (Exception e) {
            System.out.println("[RECORD] 종료 처리 실패: " + e.getMessage());
        }
        return true;
    }
}