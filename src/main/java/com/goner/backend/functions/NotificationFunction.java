package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.goner.backend.FirebaseConfig;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.firebase.cloud.FirestoreClient;
import com.google.gson.JsonObject;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;

import java.util.HashMap;
import java.util.Map;

import static com.goner.backend.ApiUtil.error;
import static com.goner.backend.ApiUtil.getString;
import static com.goner.backend.ApiUtil.parseBody;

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
}