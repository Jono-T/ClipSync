const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");
const crypto = require("node:crypto");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ROOM_KEY_A = crypto.createHash("sha256").update("clipbridge_pair_v1:K7M9P4X2").digest("hex");
const SHORT_ROOM_KEY = "not_a_64_char_sha256_room_key";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Root syncRooms enumeration and invalid roomKeys are blocked", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  await assertFails(db.collection("syncRooms").get());
  await assertFails(db.collection(`syncRooms/${SHORT_ROOM_KEY}/clips`).get());
  await assertFails(
    db.collection(`syncRooms/${SHORT_ROOM_KEY}/clips`).doc("clip_1").set({
      roomKey: SHORT_ROOM_KEY,
      content: "hello",
      contentHash: "abc123",
      contentType: "TEXT",
      sourceDeviceId: "android_1",
      sourceDeviceName: "Pixel",
      pinned: false,
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Paired Android devices can create, list, pin, deduplicate, and delete clips", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  const created = new Date(Date.now() - 5000);

  // Empty room list succeeds
  await assertSucceeds(db.collection(`syncRooms/${ROOM_KEY_A}/clips`).get());

  // Create clip matching ClipboardRepository.pushClip
  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_1").set({
      roomKey: ROOM_KEY_A,
      content: "https://developer.android.com",
      contentHash: "deadbeef1234",
      contentType: "URL",
      sourceDeviceId: "android_dev_1",
      sourceDeviceName: "Pixel 9",
      pinned: false,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Pin toggle partial update
  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_1").update({
      pinned: true,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Deduplication update from second Android device
  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_1").update({
      content: "https://developer.android.com",
      contentHash: "deadbeef1234",
      contentType: "URL",
      sourceDeviceId: "android_dev_2",
      sourceDeviceName: "Galaxy S25",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost @DocumentId 'id' leakage
  await assertFails(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_2").set({
      id: "clip_2",
      roomKey: ROOM_KEY_A,
      content: "test",
      contentHash: "1234",
      contentType: "TEXT",
      sourceDeviceId: "android_dev_1",
      sourceDeviceName: "Pixel 9",
      pinned: false,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_1").update({
      createdAt: new Date(Date.now() - 200),
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // Reject future timestamp
  await assertFails(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_future").set({
      roomKey: ROOM_KEY_A,
      content: "future",
      contentHash: "fut123",
      contentType: "TEXT",
      sourceDeviceId: "android_dev_1",
      sourceDeviceName: "Pixel 9",
      pinned: false,
      createdAt: new Date(Date.now() + 60000),
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  // Delete succeeds
  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("clip_1").delete()
  );
});

test("Paired Android devices can register, update, and remove devices in the pairing room", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 4000);

  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/devices`).doc("android_dev_1").set({
      roomKey: ROOM_KEY_A,
      deviceName: "Pixel 9",
      syncEnabled: true,
      backgroundMode: "SHIZUKU",
      appVersion: "4.0",
      lastSeenAt: now,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/devices`).doc("android_dev_1").update({
      deviceName: "Pixel 9 Pro",
      syncEnabled: false,
      backgroundMode: "ADB",
      appVersion: "4.0",
      lastSeenAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject deprecated desktop background mode enum
  await assertFails(
    db.collection(`syncRooms/${ROOM_KEY_A}/devices`).doc("bad_dev").set({
      roomKey: ROOM_KEY_A,
      deviceName: "Desktop",
      syncEnabled: true,
      backgroundMode: "DESKTOP_AGENT",
      appVersion: "4.0",
      lastSeenAt: now,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/devices`).doc("android_dev_1").delete()
  );
});

test("Encrypted image clips up to the size limit are accepted, larger ones rejected", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  const created = new Date(Date.now() - 5000);
  const clip = (content) => ({
    roomKey: ROOM_KEY_A,
    content,
    contentHash: "imagehash",
    contentType: "TEXT",
    sourceDeviceId: "android_dev_1",
    sourceDeviceName: "Pixel 9",
    pinned: false,
    createdAt: created,
    updatedAt: created,
  });

  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("image_ok").set(clip("e2b:" + "A".repeat(949000)))
  );
  await assertFails(
    db.collection(`syncRooms/${ROOM_KEY_A}/clips`).doc("image_too_big").set(clip("e2b:" + "A".repeat(950001)))
  );
});

test("The Chrome extension can register as a WEB device", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 4000);
  await assertSucceeds(
    db.collection(`syncRooms/${ROOM_KEY_A}/devices`).doc("web_0123456789abcdef").set({
      roomKey: ROOM_KEY_A,
      deviceName: "Chrome on Windows",
      syncEnabled: true,
      backgroundMode: "WEB",
      appVersion: "web-1",
      lastSeenAt: now,
      createdAt: now,
      updatedAt: now,
    })
  );
});
