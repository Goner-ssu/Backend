package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.google.cloud.firestore.*;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

import static com.goner.backend.ApiUtil.error;
import static com.goner.backend.ApiUtil.getString;
import static com.goner.backend.ApiUtil.parseBody;
import com.goner.backend.PushUtil;
import com.google.cloud.Timestamp;
import java.util.List;
import com.goner.backend.PushUtil;

public class NotificationFunction implements HttpFunction {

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

        if (path.equals("/token") && method.equals("POST")) {
            saveToken(request, response, db, uid);
        } else if (path.equals("/token/delete") && method.equals("POST")) {
            deleteToken(request, response, db, uid);
        } else if (path.equals("/poke") && method.equals("POST")) {
            poke(request, response, db, uid);
        } else if (path.equals("/setting") && method.equals("POST")) {
            saveSetting(request, response, db, uid);
        } else {
            error(response, 404, "not_found");
        }
    }

    // 요청 본문에서 토큰 꺼내기. 잘못된 요청이면 에러 응답 후 null
    private String readToken(HttpRequest request, HttpResponse response) throws Exception {
        JsonObject body = parseBody(request);
        if (body == null) {
            error(response, 400, "invalid_body");
            return null;
        }

        String token = getString(body, "token");
        // 토큰을 문서 ID로 쓰기 때문에 '/'는 허용하지 않음
        if (token.isEmpty() || token.length() > 1000 || token.contains("/")) {
            error(response, 400, "invalid_token");
            return null;
        }
        return token;
    }

    // 로그아웃할 때 이 기기의 토큰 삭제
    private void deleteToken(HttpRequest request, HttpResponse response, Firestore db, String uid) throws Exception {
        String token = readToken(request, response);
        if (token == null) return;

        DocumentReference ref = db.collection("fcmTokens").document(token);
        DocumentSnapshot doc = ref.get().get();
        // 본인 토큰만 삭제
        if (doc.exists() && uid.equals(doc.getString("uid"))) {
            ref.delete().get();
        }

        response.getWriter().write("{\"ok\":true}");
    }
    // 기기의 FCM 토큰 저장
    private void saveToken(HttpRequest request, HttpResponse response, Firestore db, String uid) throws Exception {
        String token = readToken(request, response);
        if (token == null) return;

        Map<String, Object> data = new HashMap<>();
        data.put("uid", uid);
        data.put("updatedAt", FieldValue.serverTimestamp());

        // 같은 기기에서 다른 계정으로 로그인하면 주인이 새 계정으로 바뀜
        db.collection("fcmTokens").document(token).set(data).get();

        response.getWriter().write("{\"ok\":true}");
    }

    // 콕 찌르기: 같은 약속의 참여자끼리, 약속 종료 전까지
    private void poke(HttpRequest request, HttpResponse response, Firestore db, String uid) throws Exception {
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
        String friendCode = getString(body, "friendCode");
        if (!friendCode.matches("^[a-z0-9]{4,16}$")) {
            error(response, 400, "invalid_code");
            return;
        }

        DocumentSnapshot appointment = db.collection("appointments").document(id).get().get();
        if (!appointment.exists()) {
            error(response, 404, "appointment_not_found");
            return;
        }
        List<?> members = (List<?>) appointment.get("participantUids");
        if (!members.contains(uid)) {
            error(response, 409, "not_joined");
            return;
        }
        if ("ENDED".equals(appointment.getString("status"))
                || Timestamp.now().compareTo(appointment.getTimestamp("endTime")) >= 0) {
            error(response, 409, "appointment_closed");
            return;
        }

        DocumentSnapshot codeDoc = db.collection("friendCodes").document(friendCode).get().get();
        if (!codeDoc.exists()) {
            error(response, 404, "user_not_found");
            return;
        }
        String targetUid = codeDoc.getString("uid");
        if (uid.equals(targetUid)) {
            error(response, 409, "cannot_poke_self");
            return;
        }
        if (!members.contains(targetUid)) {
            error(response, 409, "target_not_joined");
            return;
        }

        DocumentSnapshot me = db.collection("users").document(uid).get().get();
        int sent = PushUtil.sendToUser(db, targetUid, "POKE", id,
                "콕!", me.getString("nickname") + "님이 콕 찔렀어요 (" + appointment.getString("title") + ")");

        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.addProperty("sent", sent);
        response.getWriter().write(result.toString());
    }

    private void saveSetting(HttpRequest request, HttpResponse response, Firestore db, String uid) throws Exception {
        JsonObject body = parseBody(request);
        if (body == null) {
            error(response, 400, "invalid_body");
            return;
        }
        String enabled = getString(body, "enabled");
        if (!enabled.equals("true") && !enabled.equals("false")) {
            error(response, 400, "invalid_enabled");
            return;
        }

        DocumentReference userRef = db.collection("users").document(uid);
        if (!userRef.get().get().exists()) {
            error(response, 404, "user_not_found");
            return;
        }
        userRef.set(Map.of("notificationEnabled", enabled.equals("true")), SetOptions.merge()).get();

        response.getWriter().write("{\"ok\":true}");
    }

}