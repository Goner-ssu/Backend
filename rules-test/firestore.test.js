const { initializeTestEnvironment, assertFails, assertSucceeds } = require('@firebase/rules-unit-testing');
const fs = require('fs');

let env;
beforeAll(async () => {
    env = await initializeTestEnvironment({
        projectId: 'goner-ssu',
        firestore: { rules: fs.readFileSync('../firestore.rules', 'utf8'), host: '127.0.0.1', port: 8080 },
    });
});
afterAll(() => env.cleanup());
beforeEach(() => env.clearFirestore());

describe('users', () => {
    test('비로그인은 읽기 불가', async () => {
        const db = env.unauthenticatedContext().firestore();
        await assertFails(db.doc('users/alice').get());
    });
    test('본인 문서 읽기 가능', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertSucceeds(db.doc('users/alice').get());
    });
    test('남의 문서 읽기 불가', async () => {
        const db = env.authenticatedContext('bob').firestore();
        await assertFails(db.doc('users/alice').get());
    });
    test('본인 문서 생성 가능', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertSucceeds(db.doc('users/alice').set({ nickname: 'a' }));
    });
    test('남의 문서 쓰기 불가', async () => {
        const db = env.authenticatedContext('bob').firestore();
        await assertFails(db.doc('users/alice').set({ nickname: 'hack' }));
    });
    test('본인이 누적 필드 생성 불가', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').set({ nickname: 'a', lateCount: 0 }));
    });
    test('본인이 누적 필드 수정 불가', async () => {
        await env.withSecurityRulesDisabled(async (ctx) => {
            await ctx.firestore().doc('users/alice').set({ nickname: 'a', lateCount: 3 });
        });
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').update({ lateCount: 0 }));
        await assertSucceeds(db.doc('users/alice').update({ nickname: 'new' }));
    })
    test('본인이 서버 전용 필드 생성 불가', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').set({ nickname: 'a', friendCode: 'abcd' }));
        await assertFails(db.doc('users/alice').set({ nickname: 'a', onboardingCompleted: true }));
        await assertFails(db.doc('users/alice').set({ nickname: 'a', notificationEnabled: true }));
    });
    test('본인이 서버 전용 필드 수정 불가', async () => {
        await env.withSecurityRulesDisabled(async (ctx) => {
            await ctx.firestore().doc('users/alice').set({
                nickname: 'a', friendCode: 'abcd',
                onboardingCompleted: false, notificationEnabled: false
            });
        });
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').update({ friendCode: 'hack' }));
        await assertFails(db.doc('users/alice').update({ onboardingCompleted: true }));
        await assertFails(db.doc('users/alice').update({ notificationEnabled: true }));
        await assertSucceeds(db.doc('users/alice').update({ nickname: 'new' }));
    });

    test('친구코드 변경 시각과 참여 횟수 수정 불가', async () => {
        await env.withSecurityRulesDisabled(async (ctx) => {
            await ctx.firestore().doc('users/alice').set({
                nickname: 'a', friendCodeChangedAt: 100, appointmentCount: 3
            });
        });
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').update({ friendCodeChangedAt: 0 }));
        await assertFails(db.doc('users/alice').update({ appointmentCount: 0 }));
    });

    test('본인 문서 삭제 불가', async () => {
        await env.withSecurityRulesDisabled(async (ctx) => {
            await ctx.firestore().doc('users/alice').set({ nickname: 'a' });
        });
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('users/alice').delete());
    });
});

describe('기본 차단', () => {
    test('정의 안 된 컬렉션은 로그인해도 접근 불가', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('appointments/a1').get());
        await assertFails(db.doc('appointments/a1').set({ x: 1 }));
    });
});


describe('appointments', () => {
    beforeEach(async () => {
        await env.withSecurityRulesDisabled(async (ctx) => {
            const db = ctx.firestore();
            await db.doc('appointments/a1').set({
                participantUids: ['alice'], invitedUids: ['bob']
            });
            await db.doc('appointments/a1/participants/alice').set({ status: 'JOINED' });
        });
    });

    test('참여자와 초대받은 사람은 읽기 가능', async () => {
        for (const uid of ['alice', 'bob']) {
            const db = env.authenticatedContext(uid).firestore();
            await assertSucceeds(db.doc('appointments/a1').get());
            await assertSucceeds(db.collection('appointments/a1/participants').get());
        }
    });
    test('내 약속 목록 조회 가능', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertSucceeds(db.collection('appointments')
            .where('participantUids', 'array-contains', 'alice').get());
    });
    test('관계없는 사람은 읽기 불가', async () => {
        const db = env.authenticatedContext('carol').firestore();
        await assertFails(db.doc('appointments/a1').get());
        await assertFails(db.collection('appointments/a1/participants').get());
        await assertFails(db.collection('appointments').get());
    });
    test('참여자도 직접 쓰기 불가', async () => {
        const db = env.authenticatedContext('alice').firestore();
        await assertFails(db.doc('appointments/a1').update({ title: 'hack' }));
        await assertFails(db.doc('appointments/a1/participants/alice').update({ status: 'X' }));
    });
});