const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_voxel_123";
const BOB_UID = "bob_voxel_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validScanPayload(userId, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId,
    title: "Architectural Studio Loft",
    pointCount: 18420,
    triangleCount: 9120,
    voxelSizeMeters: 0.02,
    widthMeters: 4.8,
    depthMeters: 3.8,
    heightMeters: 2.72,
    captureMode: "ARCORE_DEPTH",
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function validMeasurementPayload(userId, scanId, overrides = {}) {
  return {
    userId,
    scanId,
    label: "Sofa Wall Span",
    startX: -1.1,
    startY: 0.45,
    startZ: -1.6,
    endX: 1.05,
    endY: 0.45,
    endZ: -1.6,
    distanceMeters: 2.15,
    createdAt: new Date(Date.now() - 1500),
    ...overrides,
  };
}

function validSemanticObjectPayload(userId, scanId, overrides = {}) {
  return {
    userId,
    scanId,
    label: "Pencil Box",
    category: "DESK_ITEM",
    confidence: 0.92,
    centerX: -0.83,
    centerY: 0.82,
    centerZ: -1.16,
    sizeX: 0.22,
    sizeY: 0.08,
    sizeZ: 0.12,
    source: "GEMINI_VISION",
    exitMarker: false,
    createdAt: new Date(Date.now() - 1200),
    ...overrides,
  };
}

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

test("Unauthenticated user: denied all reads and writes on scans and measurements", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("scans").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc("scan_001")
      .set(validScanPayload(ALICE_UID))
  );
});

test("Authenticated owner: create, list, get, partial updates, and delete on scans succeed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const scanRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("scans")
    .doc("scan_studio_01");

  // Mirror Kotlin ScanRepository.saveNewScan (NO @DocumentId `id` field)
  await assertSucceeds(scanRef.set(validScanPayload(ALICE_UID)));

  // Mirror Kotlin ScanRepository.observeAndSyncCloudScans query
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .orderBy("createdAt", "desc")
      .get()
  );
  await assertSucceeds(scanRef.get());

  // Mirror Kotlin ScanRepository.renameScan partial update
  await assertSucceeds(
    scanRef.update({
      title: "Renamed Architecture Studio",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Mirror Kotlin ScanRepository.saveAiSpatialSummary partial update
  await assertSucceeds(
    scanRef.update({
      aiSummary: "Floor area 18.2 sq m supports L-shaped desk and sofa clearance.",
      updatedAt: new Date(Date.now() - 250),
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    scanRef.update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Reject ghost field / shadow update
  await assertFails(
    scanRef.update({
      title: "Injected",
      isAdmin: true,
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Reject @DocumentId `id` key on fresh create
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc("scan_bad_id_key")
      .set(validScanPayload(ALICE_UID, { id: "scan_bad_id_key" }))
  );

  // Reject tampered future timestamp
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc("scan_future")
      .set(validScanPayload(ALICE_UID, { createdAt: new Date(Date.now() + 60000) }))
  );

  await assertSucceeds(scanRef.delete());
});

test("Authenticated owner: CAMERAX_IMU_MVS scans are accepted by rules", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const scanRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("scans")
    .doc("scan_camerax_01");

  await assertSucceeds(
    scanRef.set(validScanPayload(ALICE_UID, { captureMode: "CAMERAX_IMU_MVS" }))
  );
  await assertSucceeds(scanRef.get());
});

test("Cross-user isolation: Bob cannot read, list, update, or delete Alice's scans", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx
      .firestore()
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc("alice_scan")
      .set(validScanPayload(ALICE_UID));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const aliceScanRef = bobDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("scans")
    .doc("alice_scan");

  await assertFails(aliceScanRef.get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("scans").get()
  );
  await assertFails(
    aliceScanRef.update({
      title: "Hijacked",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(aliceScanRef.delete());
});

test("Measurements subcollection: parent-gated create, list, rename, delete & orphan rejection", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const scanId = "scan_meas_01";
  const scanRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("scans")
    .doc(scanId);

  // Orphan measurement before parent scan exists MUST fail
  await assertFails(
    scanRef
      .collection("measurements")
      .doc("m_orphan")
      .set(validMeasurementPayload(ALICE_UID, scanId))
  );

  // Create parent scan, then create measurement
  await assertSucceeds(scanRef.set(validScanPayload(ALICE_UID)));

  const measRef = scanRef.collection("measurements").doc("m_001");
  await assertSucceeds(measRef.set(validMeasurementPayload(ALICE_UID, scanId)));

  // Mirror Kotlin ScanRepository.observeAndSyncCloudMeasurements query
  await assertSucceeds(
    scanRef.collection("measurements").orderBy("createdAt", "asc").get()
  );

  // Valid label update succeeds; geometry tampering fails
  await assertSucceeds(measRef.update({ label: "North Wall Width" }));
  await assertFails(measRef.update({ distanceMeters: 99.9 }));

  // Bob denied reading Alice's measurements
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc(scanId)
      .collection("measurements")
      .get()
  );

  await assertSucceeds(measRef.delete());
});

test("Semantic objects subcollection: parent-gated create, list, upgrade update, isolation & validation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const scanId = "scan_obj_01";
  const scanRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("scans")
    .doc(scanId);

  // Orphan semantic object before parent scan exists MUST fail
  await assertFails(
    scanRef
      .collection("objects")
      .doc("obj_orphan")
      .set(validSemanticObjectPayload(ALICE_UID, scanId))
  );

  // Create parent scan
  await assertSucceeds(scanRef.set(validScanPayload(ALICE_UID)));

  // Mirror Kotlin ScanRepository.saveSemanticObjects create
  const objRef = scanRef.collection("objects").doc("obj_pencil_01");
  await assertSucceeds(
    objRef.set(validSemanticObjectPayload(ALICE_UID, scanId))
  );

  // Mirror Kotlin ScanRepository.observeAndSyncCloudSemanticObjects query
  await assertSucceeds(
    scanRef.collection("objects").orderBy("createdAt", "asc").get()
  );

  // Mirror Kotlin ScanRepository.saveSemanticObjects update (upgrading label/confidence)
  await assertSucceeds(
    objRef.update({
      label: "Blue Pencil Box",
      category: "DESK_ITEM",
      confidence: 0.96,
      centerX: -0.82,
      centerY: 0.82,
      centerZ: -1.15,
      sizeX: 0.22,
      sizeY: 0.08,
      sizeZ: 0.12,
      source: "GEMINI_VISION",
      exitMarker: false,
    })
  );

  // Reject invalid category enum
  await assertFails(
    scanRef
      .collection("objects")
      .doc("obj_bad_cat")
      .set(validSemanticObjectPayload(ALICE_UID, scanId, { category: "UNKNOWN_TYPE" }))
  );

  // Reject immutable scanId mutation on update
  await assertFails(objRef.update({ scanId: "other_scan" }));

  // Bob cannot read or delete Alice's semantic objects
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("scans")
      .doc(scanId)
      .collection("objects")
      .get()
  );

  await assertSucceeds(objRef.delete());
});
