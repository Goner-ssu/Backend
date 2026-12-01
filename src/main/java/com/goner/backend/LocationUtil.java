package com.goner.backend;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.firebase.database.FirebaseDatabase;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

// RTDB의 위치 권한을 약속 상태에 맞추거나 삭제
public class LocationUtil {
    private LocationUtil() {
    }

    // 누군가 출발한 약속이면 읽기 대상과 공유 시한을 다시 저장
    public static void sync(DocumentReference ref) {
        try {
            DocumentSnapshot doc = ref.get().get();
            if (!doc.exists() || "ENDED".equals(doc.getString("status"))) return;

            long until = doc.getTimestamp("endTime").getSeconds() * 1000;
            Map<String, Object> updates = new HashMap<>();
            boolean started = false;
            for (QueryDocumentSnapshot p : ref.collection("participants").get().get().getDocuments()) {
                if (p.get("departedAt") != null) started = true;
                if ("DEPARTED".equals(p.getString("status"))) {
                    updates.put("sharing/" + ref.getId() + "/" + p.getId(), until);
                }
            }
            if (!started) return;

            // 현재 참여자로 통째로 바꿔서 나간 사람은 빠짐
            Map<String, Object> members = new HashMap<>();
            for (Object member : (List<?>) doc.get("participantUids")) {
                members.put((String) member, true);
            }
            updates.put("members/" + ref.getId(), members);
            write(updates);
        } catch (Exception e) {
            System.out.println("[LOCATION] 권한 갱신 실패: " + e.getMessage());
        }
    }

    // 약속의 위치 데이터 전부 삭제
    public static void removeAppointment(String id) {
        try {
            Map<String, Object> updates = new HashMap<>();
            updates.put("locations/" + id, null);
            updates.put("members/" + id, null);
            updates.put("sharing/" + id, null);
            write(updates);
        } catch (Exception e) {
            System.out.println("[LOCATION] 삭제 실패: " + e.getMessage());
        }
    }

    // 약속에서 한 사람의 위치 데이터와 권한 삭제
    public static void removeMember(String id, String uid) {
        try {
            Map<String, Object> updates = new HashMap<>();
            updates.put("locations/" + id + "/" + uid, null);
            updates.put("members/" + id + "/" + uid, null);
            updates.put("sharing/" + id + "/" + uid, null);
            write(updates);
        } catch (Exception e) {
            System.out.println("[LOCATION] 삭제 실패: " + e.getMessage());
        }
    }

    private static void write(Map<String, Object> updates) throws Exception {
        FirebaseDatabase.getInstance().getReference()
                .updateChildrenAsync(updates).get(10, TimeUnit.SECONDS);
    }
}
