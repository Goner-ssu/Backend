package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.goner.backend.LocationUtil;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Query;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.WriteBatch;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.cloud.FirestoreClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.goner.backend.ApiUtil.error;

public class DeleteAccountFunction implements HttpFunction {

    @Override
    public void service(HttpRequest request, HttpResponse response) throws Exception {
        response.setContentType("application/json; charset=utf-8");

        if (!"POST".equals(request.getMethod())) {
            error(response, 405, "method_not_allowed");
            return;
        }

        String uid = AuthUtil.verifyUid(request);
        if (uid == null) {
            error(response, 401, "unauthorized");
            return;
        }

        FirebaseConfig.init();
        Firestore db = FirestoreClient.getFirestore();

        // 연결된 데이터를 먼저 삭제. 중간에 실패하면 계정이 남아서 다시 시도할 수 있음
        removeFromAppointments(db, uid);
        removeFriends(db, uid);
        deleteAll(db.collection("friendRequests").whereEqualTo("fromUid", uid));
        deleteAll(db.collection("friendRequests").whereEqualTo("toUid", uid));
        deleteAll(db.collection("fcmTokens").whereEqualTo("uid", uid));

        // 내 친구코드 문서도 같이 지우기 위해 코드를 먼저 읽어둠
        DocumentSnapshot user = db.collection("users").document(uid).get().get();
        String code = user.exists() ? user.getString("friendCode") : null;

        WriteBatch batch = db.batch();
        if (code != null) {
            batch.delete(db.collection("friendCodes").document(code));
        }
        batch.delete(db.collection("users").document(uid));
        batch.commit().get();

        // 로그인 계정(Auth) 삭제. 에뮬레이터에는 실제 구글 계정이 없어서 건너뜀
        boolean emulator = System.getenv("FIREBASE_AUTH_EMULATOR_HOST") != null;
        if (!emulator) {
            try {
                FirebaseAuth.getInstance().deleteUser(uid);
            } catch (FirebaseAuthException e) {
                error(response, 500, "auth_delete_failed");
                return;
            }
        }

        response.getWriter().write("{\"ok\":true}");
    }

    // 참여 중이거나 초대받은 모든 약속에서 나를 삭제
    private void removeFromAppointments(Firestore db, String uid) throws Exception {
        Set<String> ids = new HashSet<>();
        for (String field : List.of("participantUids", "invitedUids")) {
            for (QueryDocumentSnapshot doc : db.collection("appointments")
                    .whereArrayContains(field, uid).get().get().getDocuments()) {
                ids.add(doc.getId());
            }
        }

        for (String id : ids) {
            if (removeFromAppointment(db, id, uid)) {
                LocationUtil.removeAppointment(id);
            } else {
                LocationUtil.removeMember(id, uid);
            }
        }
    }

    // 약속 자체를 삭제했으면 true, 나만 뺐으면 false
    private boolean removeFromAppointment(Firestore db, String id, String uid) throws Exception {
        DocumentReference ref = db.collection("appointments").document(id);

        return db.runTransaction(tx -> {
            DocumentSnapshot doc = tx.get(ref).get();
            if (!doc.exists()) return true;
            List<QueryDocumentSnapshot> participants =
                    tx.get(ref.collection("participants")).get().getDocuments();

            List<Object> members = new ArrayList<>((List<?>) doc.get("participantUids"));
            List<Object> invited = new ArrayList<>((List<?>) doc.get("invitedUids"));
            members.remove(uid);
            invited.remove(uid);
            boolean closed = "ENDED".equals(doc.getString("status"))
                    || doc.getTimestamp("endTime").compareTo(Timestamp.now()) <= 0;

            // 내가 방장인 진행 전 약속이거나 남는 참여자가 없으면 약속 삭제
            if ((!closed && uid.equals(doc.getString("hostUid"))) || members.isEmpty()) {
                for (QueryDocumentSnapshot p : participants) {
                    tx.delete(p.getReference());
                }
                tx.delete(ref);
                return true;
            }

            Map<String, Object> updates = new HashMap<>();
            updates.put("participantUids", members);
            updates.put("invitedUids", invited);
            if (!closed) {
                updates.put("status", invited.isEmpty() ? "CONFIRMED" : "WAITING");
            }
            // 내가 요청해서 투표 중인 미루기는 취소
            if (uid.equals(doc.get("postpone.requesterUid"))
                    && "PENDING".equals(doc.get("postpone.status"))) {
                updates.put("postpone", FieldValue.delete());
            }
            tx.update(ref, updates);
            tx.delete(ref.collection("participants").document(uid));
            return false;
        }).get();
    }

    // 내 친구 목록과 상대의 친구 목록에서 서로 삭제
    private void removeFriends(Firestore db, String uid) throws Exception {
        for (QueryDocumentSnapshot friend : db.collection("users").document(uid)
                .collection("friends").get().get().getDocuments()) {
            db.collection("users").document(friend.getId())
                    .collection("friends").document(uid).delete().get();
            friend.getReference().delete().get();
        }
    }

    // 검색 결과 문서를 모두 삭제
    private void deleteAll(Query query) throws Exception {
        for (QueryDocumentSnapshot doc : query.get().get().getDocuments()) {
            doc.getReference().delete().get();
        }
    }
}
