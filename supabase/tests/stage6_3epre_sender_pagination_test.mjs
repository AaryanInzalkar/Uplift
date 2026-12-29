/**
 * Uplift Stage 6 — Subphase 3.E-Pre Live Sender Pagination Edge Function Tests
 *
 * Tests `remote-alarms` action = "list_sender_page" backed by Migration 007's
 * `list_sender_remote_alarms_page_tx` against local Supabase (http://127.0.0.1:54321).
 *
 * Covers:
 *   1. Unauthenticated caller rejected with 401.
 *   2. Spoofed sender_id/requested_by_user_id/p_sender_id rejected with 400.
 *   3. Empty sender result returns base_xmin on page 1, p1_end_xmax on final page, empty window.
 *   4. Multi-page `base` pagination (limit=2 across 5 alarms) with strict DESC (created_at, id).
 *   5. Sender isolation & zero private/redacted field leakage (User A cannot see User B's alarms).
 *   6. Frozen `window` pagination captures concurrent insert + update between Phase 1 and Phase 2
 *      under pinned [window_low_xid, window_upper_xid).
 *   7. Validation rejections (invalid mode/limit, mixed base/window params, half cursors,
 *      negative/overflow XID, inverted window, cursor_xid without window_upper_xid).
 *
 * NOTE: Written for live execution once Docker Desktop + uplift-local are started.
 * Cleans up ONLY its own ephemeral test fixtures using trigger-safe transaction teardown.
 */

import assert from "node:assert/strict";
import { execSync, spawnSync } from "node:child_process";

const DB_CONTAINER = "supabase_db_uplift-local";

function loadLocalEnv() {
  const raw = execSync("npx --yes supabase@3.7.0 status -o env", { encoding: "utf8" });
  const env = {};
  for (const line of raw.split(/\r?\n/)) {
    const match = line.match(/^([A-Z0-9_]+)="?(.*?)"?$/);
    if (match) env[match[1]] = match[2];
  }
  const url = env.API_URL ?? "http://127.0.0.1:54321";
  const anonKey = env.ANON_KEY ?? env.PUBLISHABLE_KEY;
  const serviceKey = env.SERVICE_ROLE_KEY ?? env.SECRET_KEY;
  assert.ok(anonKey, "Missing local ANON_KEY/PUBLISHABLE_KEY");
  assert.ok(serviceKey, "Missing local SERVICE_ROLE_KEY/SECRET_KEY");
  return { url, anonKey, serviceKey };
}

function psql(sql) {
  const res = spawnSync(
    "docker",
    ["exec", "-i", DB_CONTAINER, "psql", "-U", "postgres", "-d", "postgres", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
    { input: sql, encoding: "utf8" },
  );
  if (res.status !== 0) {
    throw new Error(`psql failed (${res.status}): ${res.stderr}`);
  }
  return (res.stdout ?? "").trim();
}

const { url: SUPABASE_URL, anonKey: ANON_KEY, serviceKey: SERVICE_ROLE_KEY } = loadLocalEnv();
const runTag = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;
const createdUserIds = [];
const createdAlarmIds = [];
const createdCircleIds = [];

async function adminRequest(reqPath, init = {}) {
  const res = await fetch(`${SUPABASE_URL}${reqPath}`, {
    ...init,
    headers: {
      apikey: SERVICE_ROLE_KEY,
      Authorization: `Bearer ${SERVICE_ROLE_KEY}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    // non-JSON
  }
  return { status: res.status, json, text };
}

async function createConfirmedUser(label) {
  const email = `s63epre_${label}_${runTag}@example.test`;
  const password = "TestPass123!";
  const created = await adminRequest("/auth/v1/admin/users", {
    method: "POST",
    body: JSON.stringify({
      email,
      password,
      email_confirm: true,
      user_metadata: { display_name: `S63EPre ${label}` },
    }),
  });
  assert.equal(created.status, 200, `create user ${label} failed: ${created.text}`);
  createdUserIds.push(created.json.id);

  const login = await fetch(`${SUPABASE_URL}/auth/v1/token?grant_type=password`, {
    method: "POST",
    headers: { apikey: ANON_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ email, password }),
  });
  const session = await login.json();
  assert.equal(login.status, 200, `login ${label} failed`);
  return { id: created.json.id, token: session.access_token };
}

async function callRemoteAlarms(token, body) {
  const headers = { "Content-Type": "application/json" };
  if (token !== undefined) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${SUPABASE_URL}/functions/v1/remote-alarms`, {
    method: "POST",
    headers,
    body: JSON.stringify(body),
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    // non-JSON
  }
  return { status: res.status, json, text };
}

const FORBIDDEN_FIELDS = [
  "cancel_reason",
  "failure_reason",
  "unconfirmed_reason",
  "expiry_outcome",
  "migration_state",
  "cancelled_by_user_id",
  "device_id",
  "scheduled_device_id",
  "target_device_id",
  "fcm_token",
  "idempotency_key",
];

function assertPrivacyProjection(alarms, expectedSenderId) {
  for (const row of alarms) {
    assert.equal(row.role, "sent");
    assert.equal(row.requested_by_user_id.toLowerCase(), expectedSenderId.toLowerCase());
    assert.ok(/^[0-9]+$/.test(String(row.last_change_xid)), "last_change_xid must be unsigned decimal string");
    for (const forbidden of FORBIDDEN_FIELDS) {
      assert.equal(Object.prototype.hasOwnProperty.call(row, forbidden), false, `Forbidden field leaked: ${forbidden}`);
    }
  }
}

const ISO_MICROS_REGEX =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,6}))?(Z|[+-](?:0\d|1[0-5]):[0-5]\d)$/;

function isoToEpochMicros(value) {
  const match = ISO_MICROS_REGEX.exec(String(value).trim());
  assert.ok(match, `Invalid ISO-8601 microsecond timestamp: ${value}`);
  const wholeMs = Date.UTC(
    Number(match[1]),
    Number(match[2]) - 1,
    Number(match[3]),
    Number(match[4]),
    Number(match[5]),
    Number(match[6]),
  );
  const fracMicros = BigInt((match[7] ?? "").padEnd(6, "0"));
  let offsetMinutes = 0n;
  const tz = match[8];
  if (tz !== "Z") {
    const sign = tz[0] === "-" ? -1n : 1n;
    const oh = BigInt(tz.slice(1, 3));
    const om = BigInt(tz.slice(4, 6));
    offsetMinutes = sign * (oh * 60n + om);
  }
  return BigInt(wholeMs) * 1000n + fracMicros - offsetMinutes * 60_000_000n;
}

function compareIsoMicros(a, b) {
  const ma = isoToEpochMicros(a);
  const mb = isoToEpochMicros(b);
  return ma < mb ? -1 : ma > mb ? 1 : 0;
}

async function main() {
  let passed = 0;
  try {
    const senderA = await createConfirmedUser("senderA");
    const senderB = await createConfirmedUser("senderB");
    const recipient = await createConfirmedUser("recipient");

    // 1. Unauthenticated rejected with 401
    const unauth = await callRemoteAlarms(undefined, { action: "list_sender_page", mode: "base" });
    assert.equal(unauth.status, 401);
    console.log("PASS 1: unauthenticated list_sender_page -> 401");
    passed++;

    // 2. Spoofed sender_id / requested_by_user_id / p_sender_id rejected with 400
    for (const spoofKey of ["sender_id", "requested_by_user_id", "p_sender_id"]) {
      const spoof = await callRemoteAlarms(senderA.token, {
        action: "list_sender_page",
        mode: "base",
        [spoofKey]: senderB.id,
      });
      assert.equal(spoof.status, 400, `Expected 400 for spoof key ${spoofKey}, got ${spoof.status}`);
    }
    console.log("PASS 2: spoofed sender keys rejected with 400");
    passed++;

    // 3. Empty sender result (base + window)
    const emptyBase = await callRemoteAlarms(senderA.token, { action: "list_sender_page", mode: "base", limit: 10 });
    assert.equal(emptyBase.status, 200, emptyBase.text);
    assert.equal(emptyBase.json.mode, "base");
    assert.equal(emptyBase.json.alarms.length, 0);
    assert.equal(emptyBase.json.has_more, false);
    assert.equal(emptyBase.json.next_cursor, null);
    assert.ok(/^[0-9]+$/.test(emptyBase.json.base_xmin));
    assert.ok(/^[0-9]+$/.test(emptyBase.json.p1_end_xmax));

    const emptyWindow = await callRemoteAlarms(senderA.token, {
      action: "list_sender_page",
      mode: "window",
      limit: 10,
      window_low_xid: emptyBase.json.base_xmin,
    });
    assert.equal(emptyWindow.status, 200, emptyWindow.text);
    assert.equal(emptyWindow.json.mode, "window");
    assert.equal(emptyWindow.json.alarms.length, 0);
    assert.equal(emptyWindow.json.has_more, false);
    assert.equal(emptyWindow.json.next_cursor, null);
    assert.equal(emptyWindow.json.window_low_xid, emptyBase.json.base_xmin);
    console.log("PASS 3: empty sender base + window pages verified");
    passed++;

    // Seed circle + recipient device + permissions directly for deterministic pagination fixtures
    const circleId = psql(
      `SELECT public.create_circle_tx('${senderA.id}', 'S63EPre Circle', 'Test', 's63epre-${runTag}') ->> 'id';`,
    );
    createdCircleIds.push(circleId);
    const recipientDeviceId = psql(
      `SELECT (public.upsert_device_registration('${recipient.id}', 'android', 's63epre_tok_${runTag}', 'RecPhone', '1.0', '16', TRUE, TRUE, TRUE)).id;`,
    );
    assert.ok(recipientDeviceId, "Expected recipientDeviceId from upsert_device_registration");
    const updatedDailyLimit = psql(
      `SELECT (public.update_remote_alarm_settings_tx('${recipient.id}', TRUE, 20, 30, 7, FALSE, NULL, 'maths')).daily_limit;`,
    );
    assert.equal(updatedDailyLimit, "20", `Expected recipient global daily_limit=20, got ${updatedDailyLimit}`);
    psql(`
      INSERT INTO public.circle_members (circle_id, user_id, role) VALUES
        ('${circleId}', '${senderB.id}', 'member'),
        ('${circleId}', '${recipient.id}', 'member');
      SELECT public.upsert_alarm_permission_tx('${recipient.id}', '${senderA.id}', TRUE, 10, NULL, 7);
      SELECT public.upsert_alarm_permission_tx('${recipient.id}', '${senderB.id}', TRUE, 10, NULL, 7);
    `);

    const makeAlarm = (senderId, label, hourOffset, keySuffix) => {
      const id = psql(`
        SELECT public.request_remote_alarm_tx(
          '${senderId}', '${recipient.id}',
          NOW() + INTERVAL '${hourOffset} hours', 'UTC', '${label}',
          '${circleId}', NULL, 's63epre-${runTag}-${keySuffix}', 'h-${keySuffix}'
        ) ->> 'alarm_id';
      `);
      createdAlarmIds.push(id);
      return id;
    };

    const aIds = [];
    for (let i = 0; i < 5; i++) {
      aIds.push(makeAlarm(senderA.id, `A${i}`, 4 + i, `a${i}`));
    }
    const bAlarmId = makeAlarm(senderB.id, "B0", 12, "b0");

    // 4. Multi-page base pagination (limit=2 across 5 senderA alarms) + isolation + privacy
    const seenBaseIds = [];
    let baseCursor = null;
    let baseXmin = null;
    let p1EndXmax = null;
    let prevBaseRow = null;
    let pages = 0;
    while (true) {
      const req = { action: "list_sender_page", mode: "base", limit: 2 };
      if (baseCursor) {
        req.cursor_created_at = baseCursor.created_at;
        req.cursor_id = baseCursor.id;
      }
      const res = await callRemoteAlarms(senderA.token, req);
      assert.equal(res.status, 200, res.text);
      assert.equal(res.json.mode, "base");
      assert.ok(res.json.alarms.length <= 2, "base page exceeded requested limit");
      assert.equal(res.json.window_low_xid, null);
      assert.equal(res.json.window_upper_xid, null);
      assertPrivacyProjection(res.json.alarms, senderA.id);
      if (pages === 0) {
        assert.ok(/^[0-9]+$/.test(res.json.base_xmin));
        baseXmin = res.json.base_xmin;
      } else {
        assert.equal(res.json.base_xmin, null, "base_xmin must only be present on first base page");
      }
      for (const row of res.json.alarms) {
        if (prevBaseRow !== null) {
          const tsCmp = compareIsoMicros(row.created_at, prevBaseRow.created_at);
          assert.ok(
            tsCmp < 0 || (tsCmp === 0 && row.alarm_id.toLowerCase() < prevBaseRow.alarm_id.toLowerCase()),
            `base rows not strictly DESC: ${prevBaseRow.created_at}/${prevBaseRow.alarm_id} -> ${row.created_at}/${row.alarm_id}`,
          );
        }
        prevBaseRow = row;
        seenBaseIds.push(row.alarm_id);
      }
      pages++;
      if (!res.json.has_more) {
        assert.ok(/^[0-9]+$/.test(res.json.p1_end_xmax));
        p1EndXmax = res.json.p1_end_xmax;
        assert.equal(res.json.next_cursor, null);
        break;
      }
      assert.equal(res.json.p1_end_xmax, null, "p1_end_xmax must only be present on final base page");
      assert.ok(res.json.alarms.length > 0, "non-final base page must not be empty");
      assert.ok(res.json.next_cursor?.created_at && res.json.next_cursor?.id);
      assert.equal(res.json.next_cursor.xid, undefined, "base next_cursor must not include xid");
      const lastBaseRow = res.json.alarms[res.json.alarms.length - 1];
      assert.equal(res.json.next_cursor.created_at, lastBaseRow.created_at, "base next_cursor.created_at mismatch");
      assert.equal(res.json.next_cursor.id, lastBaseRow.alarm_id, "base next_cursor.id mismatch");
      baseCursor = res.json.next_cursor;
      assert.ok(pages <= 5, "Too many base pages");
    }
    assert.equal(pages, 3);
    assert.deepEqual(new Set(seenBaseIds), new Set(aIds));
    assert.equal(seenBaseIds.includes(bAlarmId), false);
    assert.ok(BigInt(p1EndXmax) >= BigInt(baseXmin));
    console.log("PASS 4: multi-page base pagination (3 pages, 5 alarms) + strict DESC + cursor integrity + privacy verified");
    passed++;

    // 5. Concurrent insert + status update between Phase 1 and Phase 2 captured by frozen window
    const concurrentNewId = makeAlarm(senderA.id, "A_CONC", 14, "aconc");
    psql(`SELECT public.request_cancel_alarm_tx('${aIds[0]}', '${senderA.id}');`);

    const windowMap = new Map();
    let windowCursor = null;
    let frozenUpper = null;
    let prevWindowRow = null;
    let wPages = 0;
    while (true) {
      const req = {
        action: "list_sender_page",
        mode: "window",
        limit: 2,
        window_low_xid: baseXmin,
      };
      if (frozenUpper !== null) req.window_upper_xid = frozenUpper;
      if (windowCursor !== null) {
        req.cursor_xid = windowCursor.xid;
        req.cursor_id = windowCursor.id;
      }
      const res = await callRemoteAlarms(senderA.token, req);
      assert.equal(res.status, 200, res.text);
      assert.equal(res.json.mode, "window");
      assert.equal(res.json.base_xmin, null);
      assert.equal(res.json.p1_end_xmax, null);
      assert.ok(res.json.alarms.length <= 2, "window page exceeded requested limit");
      assert.equal(res.json.window_low_xid, baseXmin);
      if (frozenUpper === null) {
        frozenUpper = res.json.window_upper_xid;
        assert.ok(BigInt(frozenUpper) >= BigInt(baseXmin));
      } else {
        assert.equal(res.json.window_upper_xid, frozenUpper);
      }
      assertPrivacyProjection(res.json.alarms, senderA.id);
      for (const row of res.json.alarms) {
        const rowXid = BigInt(row.last_change_xid);
        assert.ok(rowXid >= BigInt(baseXmin));
        assert.ok(rowXid < BigInt(frozenUpper));
        if (prevWindowRow !== null) {
          const prevXid = BigInt(prevWindowRow.last_change_xid);
          assert.ok(
            rowXid > prevXid || (rowXid === prevXid && row.alarm_id.toLowerCase() > prevWindowRow.alarm_id.toLowerCase()),
            `window rows not strictly ASC: ${prevWindowRow.last_change_xid}/${prevWindowRow.alarm_id} -> ${row.last_change_xid}/${row.alarm_id}`,
          );
        }
        prevWindowRow = row;
        windowMap.set(row.alarm_id, row);
      }
      wPages++;
      if (!res.json.has_more) {
        assert.equal(res.json.next_cursor, null);
        break;
      }
      assert.ok(res.json.alarms.length > 0, "non-final window page must not be empty");
      assert.ok(res.json.next_cursor?.xid && res.json.next_cursor?.id);
      assert.equal(res.json.next_cursor.created_at, undefined, "window next_cursor must not include created_at");
      const lastWindowRow = res.json.alarms[res.json.alarms.length - 1];
      assert.equal(res.json.next_cursor.xid, lastWindowRow.last_change_xid, "window next_cursor.xid mismatch");
      assert.equal(res.json.next_cursor.id, lastWindowRow.alarm_id, "window next_cursor.id mismatch");
      windowCursor = res.json.next_cursor;
      assert.ok(wPages <= 10, "Too many window pages");
    }
    assert.ok(windowMap.has(concurrentNewId), "Concurrent insert missing from frozen window");
    assert.equal(windowMap.get(aIds[0])?.status, "cancel_requested", "Concurrent cancel missing from frozen window");
    assert.equal(windowMap.has(bAlarmId), false);
    console.log("PASS 5: frozen window pagination captured concurrent insert + update under pinned XID bounds");
    passed++;

    // 6. F1 microsecond precision & equal-timestamp UUID tie-breaking in base mode
    const senderMicro = await createConfirmedUser("senderMicro");
    psql(`
      INSERT INTO public.circle_members (circle_id, user_id, role) VALUES
        ('${circleId}', '${senderMicro.id}', 'member');
      SELECT public.upsert_alarm_permission_tx('${recipient.id}', '${senderMicro.id}', TRUE, 10, NULL, 7);
    `);

    const microFixtures = [
      { id: "dddddddd-0000-4000-8000-000000000001", createdAt: "2026-12-27T01:00:00.123456+00:00", frac: ".123456" },
      { id: "dddddddd-0000-4000-8000-000000000002", createdAt: "2026-12-27T01:00:00.123450+00:00", frac: ".123450" },
      { id: "dddddddd-0000-4000-8000-00000000000f", createdAt: "2026-12-27T01:00:00.123100+00:00", frac: ".123100" },
      { id: "dddddddd-0000-4000-8000-00000000000a", createdAt: "2026-12-27T01:00:00.123100+00:00", frac: ".123100" },
    ];
    for (const fx of microFixtures) {
      createdAlarmIds.push(fx.id);
      psql(`
        INSERT INTO public.alarms (
          id, alarm_type, requested_by_user_id, recipient_user_id, circle_id,
          scheduled_at, timezone_id, label, confirmation_method, status,
          state_version, request_expires_at, target_device_id, created_at, updated_at
        ) VALUES (
          '${fx.id}', 'remote', '${senderMicro.id}', '${recipient.id}', '${circleId}',
          '2026-12-28T07:00:00Z', 'UTC', 'Micro', 'maths', 'pending_device',
          1, '2026-12-28T06:55:00Z', '${recipientDeviceId}', '${fx.createdAt}', '${fx.createdAt}'
        );
      `);
    }

    const microOrder = [];
    let mCursor = null;
    for (let p = 0; p < 4; p++) {
      const req = { action: "list_sender_page", mode: "base", limit: 1 };
      if (mCursor) {
        req.cursor_created_at = mCursor.created_at;
        req.cursor_id = mCursor.id;
      }
      const res = await callRemoteAlarms(senderMicro.token, req);
      assert.equal(res.status, 200, res.text);
      assert.equal(res.json.alarms.length, 1, `Expected 1 alarm on micro page ${p + 1}`);
      const row = res.json.alarms[0];
      microOrder.push(row.alarm_id.toLowerCase());
      if (p < 3) {
        assert.equal(res.json.has_more, true);
        assert.equal(
          isoToEpochMicros(res.json.next_cursor.created_at),
          isoToEpochMicros(microFixtures[p].createdAt),
          `Expected microsecond-exact cursor ${microFixtures[p].createdAt}, got ${res.json.next_cursor.created_at}`,
        );
        assert.equal(res.json.next_cursor.created_at, row.created_at);
        assert.equal(res.json.next_cursor.id, row.alarm_id);
        mCursor = res.json.next_cursor;
      } else {
        assert.equal(res.json.has_more, false);
        assert.equal(res.json.next_cursor, null);
      }
    }
    assert.deepEqual(microOrder, microFixtures.map((f) => f.id));

    // Verify trailing-zero microsecond input and valid PostgreSQL boundary offsets (+/-15:59)
    // all resolve identically to m3 without rounding or 500 errors.
    const equivCursors = [
      "2026-12-27T01:00:00.123450+00:00",
      "2026-12-27T16:59:00.123450+15:59",
      "2026-12-26T09:01:00.123450-15:59",
    ];
    for (const equivCursor of equivCursors) {
      assert.equal(
        isoToEpochMicros(equivCursor),
        isoToEpochMicros(microFixtures[1].createdAt),
        `Equivalence fixture mismatch: ${equivCursor}`,
      );
      const eqRes = await callRemoteAlarms(senderMicro.token, {
        action: "list_sender_page",
        mode: "base",
        limit: 1,
        cursor_created_at: equivCursor,
        cursor_id: microFixtures[1].id,
      });
      assert.equal(eqRes.status, 200, `Expected 200 for cursor ${equivCursor}, got ${eqRes.status}: ${eqRes.text}`);
      assert.equal(eqRes.json.alarms.length, 1, `Expected 1 alarm after cursor ${equivCursor}`);
      assert.equal(eqRes.json.alarms[0].alarm_id.toLowerCase(), microFixtures[2].id);
    }
    console.log("PASS 6: microsecond created_at precision, trailing zeros, boundary offsets, and UUID tie-breaking verified");
    passed++;

    // 7. Strict 400 validation rejections
    const badCases = [
      { action: "list_sender_page", mode: "other" },
      { action: "list_sender_page", mode: "base", limit: 0 },
      { action: "list_sender_page", mode: "base", limit: 101 },
      { action: "list_sender_page", mode: "base", window_low_xid: "1" },
      { action: "list_sender_page", mode: "base", cursor_created_at: new Date().toISOString() },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-12-27T01:00:00.123456", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "0000-01-01T00:00:00Z", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-12-27T01:00:00+16:00", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-12-27T01:00:00-16:00", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-12-27T01:00:00+23:59", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-02-29T01:00:00Z", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-02-30T01:00:00Z", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "base", cursor_created_at: "2026-12-27T01:00:00.123450+00:00", cursor_id: "not-a-uuid" },
      { action: "list_sender_page", mode: "window", cursor_created_at: new Date().toISOString(), window_low_xid: "1" },
      { action: "list_sender_page", mode: "window" },
      { action: "list_sender_page", mode: "window", window_low_xid: "-1" },
      { action: "list_sender_page", mode: "window", window_low_xid: "18446744073709551616" },
      { action: "list_sender_page", mode: "window", window_low_xid: "100", window_upper_xid: "99" },
      { action: "list_sender_page", mode: "window", window_low_xid: "100", cursor_xid: "100", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "window", window_low_xid: "100", window_upper_xid: "200", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "window", window_low_xid: "100", window_upper_xid: "200", cursor_xid: "99", cursor_id: aIds[0] },
      { action: "list_sender_page", mode: "window", window_low_xid: "100", window_upper_xid: "200", cursor_xid: "200", cursor_id: aIds[0] },
    ];
    for (const bad of badCases) {
      const r = await callRemoteAlarms(senderA.token, bad);
      assert.equal(r.status, 400, `Expected 400 for ${JSON.stringify(bad)}, got ${r.status}: ${r.text}`);
    }
    console.log(`PASS 7: all ${badCases.length} invalid pagination requests rejected with 400`);
    passed++;

    console.log(`ALL ${passed}/7 STAGE 6 3.E-PRE SENDER PAGINATION TESTS PASSED`);
  } finally {
    if (createdAlarmIds.length > 0) {
      const idsSql = createdAlarmIds.map((id) => `'${id}'`).join(",");
      psql(`
        BEGIN;
        ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
        DELETE FROM public.alarm_events WHERE alarm_id IN (${idsSql});
        DELETE FROM public.alarm_deliveries WHERE alarm_id IN (${idsSql});
        DELETE FROM public.alarms WHERE id IN (${idsSql});
        ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
        COMMIT;
      `);
    }
    if (createdCircleIds.length > 0) {
      psql(`DELETE FROM public.circles WHERE id IN (${createdCircleIds.map((i) => `'${i}'`).join(",")});`);
    }
    if (createdUserIds.length > 0) {
      const uSql = createdUserIds.map((i) => `'${i}'`).join(",");
      psql(`
        DELETE FROM public.alarm_permissions WHERE recipient_user_id IN (${uSql}) OR sender_user_id IN (${uSql});
        DELETE FROM public.idempotency_keys WHERE user_id IN (${uSql});
        DELETE FROM public.security_audit_events WHERE actor_user_id IN (${uSql}) OR target_user_id IN (${uSql});
        DELETE FROM public.devices WHERE user_id IN (${uSql});
        DELETE FROM auth.users WHERE id IN (${uSql});
      `);
    }
    const rem = psql(`
      SELECT jsonb_build_object(
        'users', (SELECT COUNT(*) FROM auth.users),
        'alarms', (SELECT COUNT(*) FROM public.alarms),
        'devices', (SELECT COUNT(*) FROM public.devices)
      );
    `);
    console.log(`CLEANUP_VERIFY: ${rem}`);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
