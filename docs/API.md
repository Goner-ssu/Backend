# GONER API

## 배포 주소
아래 주소 뒤에 각 API 경로를 붙여서 호출 (예: 친구 목록 `https://friend-1060141471388.asia-northeast3.run.app/list`)

| API | 배포 주소 |
|---|---|
| CheckFriendCode | https://check-friend-code-1060141471388.asia-northeast3.run.app |
| SaveProfile | https://save-profile-1060141471388.asia-northeast3.run.app |
| CompleteOnboarding | https://complete-onboarding-1060141471388.asia-northeast3.run.app |
| GetMe | https://get-me-1060141471388.asia-northeast3.run.app |
| DeleteAccount | https://delete-account-1060141471388.asia-northeast3.run.app |
| Friend | https://friend-1060141471388.asia-northeast3.run.app |
| PlaceSearch | https://place-search-1060141471388.asia-northeast3.run.app |
| Appointment | https://appointment-1060141471388.asia-northeast3.run.app |
| Notification | https://notification-1060141471388.asia-northeast3.run.app |
| Postpone | https://postpone-1060141471388.asia-northeast3.run.app |
| 약속 목록에 `isHost`, 초대 목록에 `invitedAt` 추가 | GET `/list` | https://appointment-1060141471388.asia-northeast3.run.app/list |
| 알림 ON/OFF 변경, 본문 `{"enabled":true}` | POST `/setting` | https://notification-1060141471388.asia-northeast3.run.app/setting |
| Arrival | https://arrival-1060141471388.asia-northeast3.run.app |
| Record | https://record-1060141471388.asia-northeast3.run.app |

- 로컬 포트는 로컬 테스트용

## 공통
- 인증: 모든 API에 `Authorization: Bearer <Firebase ID 토큰>` 헤더 필요
- 형식: JSON (UTF-8)
- 에러 응답: `{"error":"에러코드"}`
- 공통 에러: 401 `unauthorized`

| 함수 | 메서드 | 로컬 포트 |
|---|---|---|
| CheckFriendCode | GET | 8081 |
| SaveProfile | POST | 8082 |
| CompleteOnboarding | POST | 8083 |
| GetMe | GET | 8084 |
| DeleteAccount | POST | 8085 |

## CheckFriendCode: 친구코드 중복확인
요청: `GET /?code=gahee12` (영문 소문자·숫자 4~16자)

응답: 내가 이미 쓰는 코드도 `true`
```json
{"available": true}
```
에러: 400 `invalid_code`

## SaveProfile: 프로필 저장
요청: 닉네임 1~10자
```json
{"nickname": "가희", "friendCode": "gahee12"}
```
응답
```json
{"ok": true}
```
온보딩을 마친 뒤 친구코드를 바꾸면 180일 동안 다시 바꿀 수 없음

| 상태 | 에러코드 | 의미 |
|---|---|---|
| 400 | `invalid_body` | 본문이 JSON 객체가 아님 |
| 400 | `invalid_nickname` | 닉네임 길이 오류 |
| 400 | `invalid_code` | 친구코드 형식 오류 |
| 403 | `code_change_locked` | 친구코드 변경 잠금 |
| 405 | `method_not_allowed` | POST가 아님 |
| 409 | `code_taken` | 다른 사람이 사용 중 |

## CompleteOnboarding: 온보딩 완료
요청: 값이 없으면 `false`
```json
{"notificationEnabled": true}
```
응답
```json
{"ok": true}
```
| 상태 | 에러코드 | 의미 |
|---|---|---|
| 400 | `invalid_body` | 본문이 JSON 객체가 아님 |
| 400 | `profile_required` | 프로필 저장 전 |
| 405 | `method_not_allowed` | POST가 아님 |

## GetMe: 내 정보 조회
요청: 본문 없음

응답
```json
{
  "onboardingCompleted": true,
  "notificationEnabled": false,
  "nickname": "가희",
  "friendCode": "gahee12",
  "friendCodeLocked": true,
  "friendCodeEditableAt": "2027-05-26T11:00:00Z"
}
```
- 저장 전이면 `nickname`, `friendCode`는 `null`
- 잠금이 아니면 `friendCodeEditableAt`은 `null`
- 시각은 UTC

에러: 405 `method_not_allowed`

## DeleteAccount: 회원탈퇴
요청: 본문 없음

응답
```json
{"ok": true}
```
- 사용자 정보, 친구코드, 로그인 계정 삭제 (에뮬레이터에서는 로그인 계정 삭제 생략)

| 상태 | 에러코드 | 의미 |
|---|---|---|
| 405 | `method_not_allowed` | POST가 아님 |
| 500 | `auth_delete_failed` | 로그인 계정 삭제 실패 (Firestore 정보는 이미 삭제됨) |

- 함께 삭제: 친구 관계, 친구 요청, FCM 토큰, 위치 데이터
- 약속: 내가 방장인 진행 전 약속은 삭제, 그 밖의 약속은 참여자에서 나만 삭제

## Friend (로컬 포트 8086)

### GET /search?code=친구코드
응답: `{"nickname":"bob","friendCode":"bob12","isMe":false,"relation":"NONE"}`
- `relation`: `SELF`, `FRIEND`, `REQUEST_SENT`, `REQUEST_RECEIVED`, `NONE`
- 에러: 400 `invalid_code`, 404 `user_not_found`

### POST /request
요청: `{"friendCode":"bob12"}`
응답: `{"ok":true}` (요청은 7일 뒤 만료)
에러: 400 `invalid_body` `invalid_code` `cannot_add_self`, 404 `user_not_found`,
409 `already_friends` `already_requested` `request_received`

### GET /requests
응답: `{"received":[{"nickname":"alice","friendCode":"alice1","createdAt":"..."}],"sent":[]}`
- 만료된 요청은 제외, 시각은 UTC

### POST /accept, /reject, /cancel
요청: `{"friendCode":"상대 친구코드"}`
응답: `{"ok":true}`
- accept·reject는 받은 요청, cancel은 보낸 요청에 사용
  에러: 400 `invalid_body` `invalid_code` `cannot_add_self`,
  404 `user_not_found` `request_not_found`

### GET /list
응답: `{"friends":[{"nickname":"bob","friendCode":"bob12"}]}`

### POST /remove
요청: `{"friendCode":"상대 친구코드"}`
응답: `{"ok":true}`
에러: 400 `invalid_body` `invalid_code` `cannot_add_self`,
404 `user_not_found` `not_friend`


## PlaceSearch (로컬 포트 8087)

### GET /search?query=검색어
응답: `{"places":[{"name":"...","address":"...","roadAddress":"...","lat":37.49,"lng":126.95}]}`
에러: 400 `invalid_query`, 401 `unauthorized`, 405 `method_not_allowed`, 500 `server_config`, 502 `search_failed`


## Appointment (로컬 포트 8088)

### POST /create
요청: `{"title":"저녁","placeName":"숭실대","placeAddress":"서울","placeLat":37.49,"placeLng":126.95,"appointmentTime":"2027-01-01T19:00:00+09:00","penaltyType":"CUSTOM","penaltyText":"커피","invitees":["bob12"]}`
- title 1~20자, 초대는 친구 최대 7명
- penaltyType: `MEAL`, `COFFEE`, `CUSTOM`, `NONE` (`CUSTOM`만 penaltyText 1~50자 필수)
  응답: `{"ok":true,"appointmentId":"..."}`
  에러: 400 `invalid_body` `invalid_title` `invalid_place` `invalid_time` `invalid_penalty` `invalid_invitees` `not_friend`
- 초대한 친구에게 알림 전송. 알림 데이터: `type`(`INVITE`), `appointmentId`

### GET /list
응답: `{"appointments":[...],"invitations":[]}`
- 항목: `id` `title` `placeName` `appointmentTime` `status` `memberCount` `waitingCount` `members`
- 약속 시각 순, 시각은 UTC
- 각 항목에 `isHost` 포함, `invitations` 항목에는 `invitedAt`(UTC) 포함

### GET /detail?id=약속ID
응답: 목록 항목 + `placeAddress` `placeLat` `placeLng` `endTime` `penaltyType` `penaltyText` `isHost` `myStatus` `participants`
- myStatus: `JOINED`, `INVITED`, `NONE`(참여자 목록은 빈 배열)
  에러: 400 `invalid_id`, 404 `appointment_not_found`
- 미루기 요청이 있으면 참여자에게 `postpone` 포함: `status`, `minutes`, `expiresAt`, `requesterNickname`, `isRequester`, `myVote`(`AGREE`, `REJECT`, `NONE`), `agreeCount`
- 실시간 구독 시 `postpone.status`가 `PENDING`이어도 `expiresAt`이 지났으면 앱에서 부결로 표시
- participants 추가 필드: `uid`(RTDB 위치의 키와 같음), `rank`, `arrivedAt`, `lateMinutes`
- 도착한 사람은 세 값이 모두 있음. 미도착(`ABSENT`)은 `lateMinutes`만 있고, 그 전에는 셋 다 없음
- participants의 `departedAt`: 출발한 사람만 있음
- postpone의 `agreeUids`, `rejectUids`: participants의 `uid`와 비교. 요청자는 `agreeUids`에 포함

### POST /join, /decline, /leave
요청: `{"appointmentId":"..."}`
응답: `{"ok":true}`
- 초대한 사람이 모두 응답하면 status가 `CONFIRMED`
- leave: 방장 불가, 출발 전, 약속 1시간 전까지
  에러: 400 `invalid_body` `invalid_id`, 404 `appointment_not_found`,
  409 `already_joined` `appointment_closed` `appointment_full` `not_invited` `not_joined` `host_cannot_leave` `leave_closed`

### POST /update
요청: `appointmentId` + `/create`의 필드 (`invitees` 제외, 전체 값을 보냄)

### POST /delete
요청: `{"appointmentId":"..."}`
- 둘 다 방장만, 약속 1시간 전까지. 응답: `{"ok":true}`
  에러: 404 `appointment_not_found`, 409 `not_host` `edit_closed`, 400은 `/create`와 같음 + `invalid_id`

### 실시간 구독 (앱에서 직접 읽기)
- `appointments/{id}`, `appointments/{id}/participants`: 참여자·초대받은 사람만 읽기, 쓰기 불가
- 목록: `participantUids` 또는 `invitedUids`에 `array-contains` 내 uid 조건 필수
- 약속이 삭제되거나 권한이 없어지면 `PERMISSION_DENIED`가 올 수 있음


## Notification (로컬 포트 8089)

### POST /token
- 요청: `{"token":"FCM 토큰"}`
- 응답: `{"ok":true}`
- 에러: 400 `invalid_body`, `invalid_token`

### POST /token/delete
- 로그아웃하기 전에 호출
- 요청: `{"token":"FCM 토큰"}`
- 응답: `{"ok":true}`
- 에러: 400 `invalid_body`, `invalid_token`

### POST /poke
- 요청: `{"appointmentId":"약속ID","friendCode":"상대 친구코드"}`
- 응답: `{"ok":true,"sent":1}` (`sent`가 0이면 상대가 알림을 껐거나 등록된 기기가 없음)
- 에러: 400 `invalid_body`, `invalid_id`, `invalid_code` / 404 `appointment_not_found`, `user_not_found` / 409 `not_joined`, `appointment_closed`, `cannot_poke_self`, `target_not_joined`
- 알림 데이터: `type`(`POKE`), `appointmentId`

### POST /setting
- 요청: `{"enabled":true}`
- 응답: `{"ok":true}` (현재 값은 GetMe의 `notificationEnabled`)
- 에러: 400 `invalid_body`, `invalid_enabled` / 404 `user_not_found`


## Postpone (로컬 포트 8090)

### POST /request
- 요청: `{"appointmentId":"약속ID","minutes":10}` (10, 20, 30)
- 응답: `{"ok":true}` (약속당 1번, 부결 포함. 투표는 최대 5분)
- 에러: 400 `invalid_body`, `invalid_id`, `invalid_minutes` / 404 `appointment_not_found` / 409 `not_joined`, `postpone_closed`, `already_postponed`
- 알림 데이터: `type`(`POSTPONE_REQUEST`), `appointmentId`

### POST /vote
- 요청: `{"appointmentId":"약속ID","agree":true}`
- 응답: `{"ok":true,"status":"PENDING"}` (`PENDING`, `APPROVED`, `REJECTED`)
- 요청자를 제외한 참여자 전원이 찬성하면 승인, 한 명이라도 반대하면 부결, 마감까지 전원 찬성이 없어도 부결
- 에러: 400 `invalid_body`, `invalid_id`, `invalid_agree` / 404 `appointment_not_found` / 409 `not_joined`, `no_postpone`, `vote_closed`, `already_voted`
- 결과 알림 데이터: `type`(`POSTPONE_RESULT`), `appointmentId`


## Arrival (로컬 포트 8091)

### POST /depart
- 요청: `{"appointmentId":"약속ID"}`
- 응답: `{"ok":true,"shareUntil":1798793999000}` (위치 공유 종료 시각, ms)
- 약속 2시간 전부터 종료 전까지, 다시 호출 가능
- 에러: 400 `invalid_body`, `invalid_id` / 404 `appointment_not_found` / 409 `not_joined`, `appointment_closed`, `too_early`, `already_arrived`

### POST /arrive
- 요청: `{"appointmentId":"약속ID"}`
- 호출 직전에 위치를 RTDB에 쓰고, 쓰기 성공 후 호출
- 응답: `{"ok":true,"arrivedAt":"...","rank":1,"lateMinutes":0}`
- 100m 이내, 위치는 30초 이내, accuracy 50m 이하. 늦은 시간은 분 단위 올림
- 에러: 400 `invalid_body`, `invalid_id` / 404 `appointment_not_found` / 409 `not_joined`, `appointment_closed`, `already_arrived`, `not_departed`, `no_location`, `stale_location`, `low_accuracy`, `too_far`

### POST /finish
- 요청: `{"appointmentId":"약속ID"}`
- 응답: `{"ok":true}` (종료 시각 이후 또는 전원 도착. 위치 데이터 삭제)
- 도착 못 한 참여자는 `ABSENT`
- 에러: 400 `invalid_body`, `invalid_id` / 404 `appointment_not_found` / 409 `not_joined`, `not_ended`

### POST /cleanup
- 서버 전용 (앱에서 호출하지 않음). Cloud Scheduler가 10분마다 호출
- 헤더 `X-Cleanup-Key`가 서버의 `CLEANUP_KEY`와 같아야 함
- 종료 시각이 지난 약속을 모두 종료하고 위치 삭제
- 응답: `{"ok":true,"ended":1}` / 에러: 401 `unauthorized`

## Record (로컬 포트 8092)

### GET /list
- 내가 참여한 끝난 약속, 최근 순
- 응답: `{"summary":{"totalCount":1,"lateCount":1,"totalLateMinutes":5},"records":[{"appointmentId","title","placeName","appointmentTime","memberCount","penaltyType","penaltyText","status","rank","lateMinutes"}]}`
- `status`: `ARRIVED` 또는 `ABSENT`. `rank`는 도착한 경우만 있음

### GET /ranking
- 나와 친구들의 전체 기간 지각 순위
- `countRank`: 지각 횟수 등수, `timeRank`: 총 지각 시간 등수. 많을수록 1등, 같으면 같은 등수
- 응답: `{"ranking":[{"nickname","friendCode","isMe":true,"totalCount":5,"lateCount":1,"countRank":2,"totalLateMinutes":12,"timeRank":1}]}`
- 목록은 정렬하지 않음. 앱에서 보여줄 등수로 정렬
- 필드는 항상 있음. 지각 값이 0이면(끝난 약속이 없는 경우 포함) 해당 등수는 `0`
