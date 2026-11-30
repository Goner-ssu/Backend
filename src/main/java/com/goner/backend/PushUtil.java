package com.goner.backend;

import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.QueryDocumentSnapshot;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.Notification;

public class PushUtil {
    private PushUtil() {
    }

    // 한 유저의 모든 기기에 알림 전송. 전송한 기기 수를 반환
    public static int sendToUser(Firestore db, String uid, String type, String appointmentId,
                                 String title, String body) throws Exception {
        // 알림을 꺼둔 유저에게는 보내지 않음
        DocumentSnapshot user = db.collection("users").document(uid).get().get();
        if (!user.exists() || !Boolean.TRUE.equals(user.getBoolean("notificationEnabled"))) {
            return 0;
        }

        int count = 0;
        for (QueryDocumentSnapshot doc : db.collection("fcmTokens")
                .whereEqualTo("uid", uid).get().get().getDocuments()) {
            String token = doc.getId();

            // 로컬에는 FCM 에뮬레이터가 없어서 로그만 남김
            if (System.getenv("FIREBASE_AUTH_EMULATOR_HOST") != null) {
                System.out.println("[PUSH] to=" + uid + " type=" + type + " " + title + " / " + body);
                count++;
                continue;
            }

            Message message = Message.builder()
                    .setToken(token)
                    .setNotification(Notification.builder()
                            .setTitle(title)
                            .setBody(body)
                            .build())
                    .putData("type", type)
                    .putData("appointmentId",appointmentId)
                    .build();
            try {
                FirebaseMessaging.getInstance().send(message);
                count++;
            } catch (FirebaseMessagingException e) {
                // 앱 삭제 등으로 못 쓰게 된 토큰은 삭제
                if (e.getMessagingErrorCode() == MessagingErrorCode.UNREGISTERED) {
                    doc.getReference().delete().get();
                } else {
                    System.out.println("[PUSH] 전송 실패: " + e.getMessage());
                }
            }
        }
        return count;
    }
}