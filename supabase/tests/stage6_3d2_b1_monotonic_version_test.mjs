/**
 * Uplift Stage 6 — Subphase 3.D.2 B1-A: Trigger-Enforced Monotonic state_version
 * Live Two-Connection PostgreSQL Test Suite (DB-1 through DB-7)
 *
 * Uses independent persistent `docker exec -i supabase_db_uplift-local psql` sessions
 * synchronized deterministically via SQL output sentinels (ZERO arbitrary sleeps).
 *
 * Tests:
 *   DB-1: Reverse-XID commit order (earlier X1 commits after later X2; state_version monotonic, no double-increment).
 *   DB-2: FK circle_id -> NULL on inactive (reverse-XID, +1), active (cancel + FK, +2), and already-NULL control (unchanged).
 *   DB-3: MVCC update commits before Phase 2 Page 1 -> window captures updated row.
 *   DB-4: MVCC update remains uncommitted at Phase 2 Page 1 -> incomplete coverage detected; post-commit retry succeeds.
 *   DB-5: Transaction rollback leaves zero partial revision/XID changes; next commit advances cleanly.
 *   DB-6: INSERT forces state_version=1; regression/skip UPDATEs forced to OLD+1; immutability preserved.
 *   DB-7: Actual Migration 008 file applied to isolated DB `uplift_b1_db7_test` (with pre-008 rollback atomicity check).
 *
 * Cleans up ONLY test-owned synthetic UUIDs in `finally` and drops `uplift_b1_db7_test`.
 */

import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const MIGRATIONS_DIR = path.resolve(__dirname, "..", "migrations");
const CONTAINER = "supabase_db_uplift-local";
const DB_MAIN = "postgres";
const DB_ISOLATED = "uplift_b1_db7_test";
const RUN_TAG = `b1_${Date.now()}`;

const U_S1 = "71111111-1111-4111-8111-111111111101";
const U_S2 = "71111111-2222-4111-8111-111111111102";
const U_R  = "72222222-3333-4222-8222-222222222201";

let passed = 0;
let failed = 0;

function psql(sql, { db = DB_MAIN, allowError = false } = {}) {
  const r = spawnSync(
    "docker",
    ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", db, "-q", "-t", "-A", "-v", "ON_ERROR_STOP=1"],
    { input: sql, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 },
  );
  if (!allowError && r.status !== 0) {
    throw new Error(`psql(${db}) failed (${r.status}): ${(r.stderr || "").trim()}`);
  }
  return { code: r.status, stdout: (r.stdout || "").trim(), stderr: (r.stderr || "").trim() };
}

function openSession(db = DB_MAIN) {
  const p = spawn(
    "docker",
    ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", db, "-q", "-t", "-A"],
    { stdio: ["pipe", "pipe", "pipe"] },
  );
  let outBuf = "";
  let errBuf = "";
  const waiters = [];
  let seq = 0;
  p.stdout.on("data", (d) => {
    outBuf += d.toString("utf8");
    while (waiters.length > 0) {
      const idx = outBuf.indexOf(waiters[0].marker);
      if (idx < 0) break;
      const body = outBuf.slice(0, idx).trim();
      outBuf = outBuf.slice(idx + waiters[0].marker.length);
      const err = errBuf.trim();
      errBuf = "";
      waiters.shift().resolve({ stdout: body, stderr: err });
    }
  });
  p.stderr.on("data", (d) => {
    errBuf += d.toString("utf8");
  });
  return {
    q(sql) {
      return new Promise((resolve) => {
        const marker = `__B1M_${++seq}__`;
        waiters.push({ marker, resolve });
        p.stdin.write(`${sql}\n\\echo ${marker}\n`);
      });
    },
    async close() {
      try { p.stdin.end("\\q\n"); } catch { /* ignore */ }
      await new Promise((resolve) => p.on("close", resolve));
    },
  };
}

function parseJsonLine(text, label) {
  const lines = text.split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
  assert.ok(lines.length > 0, `${label}: empty stdout`);
  return JSON.parse(lines[lines.length - 1]);
}

function getAlarmRow(alarmId, db = DB_MAIN) {
  const res = psql(`
    SELECT json_build_object(
      'id', id,
      'alarm_type', alarm_type,
      'circle_id', circle_id,
      'label', label,
      'status', status,
      'scheduled_at', scheduled_at,
      'state_version', state_version,
      'last_change_xid', last_change_xid::TEXT,
      'updated_at', updated_at
    )::TEXT
    FROM public.alarms
    WHERE id = '${alarmId}';
  `, { db });
  assert.ok(res.stdout, `alarm ${alarmId} not found in ${db}`);
  return JSON.parse(res.stdout);
}

async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log(`PASS: ${name}`);
  } catch (err) {
    failed++;
    console.error(`FAIL: ${name} -> ${err.stack || err.message}`);
  }
}

async function cleanupMainDb() {
  psql(`
    BEGIN;
    ALTER TABLE public.alarms DISABLE TRIGGER alarms_forbid_delete;
    DELETE FROM public.alarms
    WHERE recipient_user_id IN ('${U_R}', '${U_S1}', '${U_S2}')
       OR requested_by_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    ALTER TABLE public.alarms ENABLE TRIGGER alarms_forbid_delete;
    COMMIT;
    DELETE FROM public.alarm_permissions WHERE recipient_user_id = '${U_R}' OR sender_user_id IN ('${U_S1}', '${U_S2}');
    DELETE FROM public.user_blocks WHERE blocker_user_id IN ('${U_R}', '${U_S1}', '${U_S2}') OR blocked_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.circles WHERE owner_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.idempotency_keys WHERE user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.security_audit_events WHERE actor_user_id IN ('${U_R}', '${U_S1}', '${U_S2}') OR target_user_id IN ('${U_R}', '${U_S1}', '${U_S2}');
    DELETE FROM public.devices WHERE user_id = '${U_R}';
    DELETE FROM auth.users WHERE id IN ('${U_R}', '${U_S1}', '${U_S2}');
  `);
}

function setupMainFixtures(db = DB_MAIN, tag = RUN_TAG) {
  const res = psql(`
    INSERT INTO auth.users (id, instance_id, aud, role, email, raw_user_meta_data, created_at, updated_at) VALUES
      ('${U_S1}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 'b1_s1_${tag}@example.test', '{"display_name":"B1 S1"}'::jsonb, NOW(), NOW()),
      ('${U_S2}', '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 'b1_s2_${tag}@example.test', '{"display_name":"B1 S2"}'::jsonb, NOW(), NOW()),
      ('${U_R}',  '00000000-0000-0000-0000-000000000000', 'authenticated', 'authenticated', 'b1_r_${tag}@example.test',  '{"display_name":"B1 R"}'::jsonb,  NOW(), NOW());
    UPDATE public.profiles SET username = 'b1s1_${tag.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_S1}';
    UPDATE public.profiles SET username = 'b1s2_${tag.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_S2}';
    UPDATE public.profiles SET username = 'b1r_${tag.slice(-8)}', onboarding_completed_at = NOW() WHERE id = '${U_R}';
    UPDATE public.user_settings SET timezone_id = 'UTC' WHERE user_id = '${U_R}';
    SELECT json_build_object(
      'dev_id', (public.upsert_device_registration('${U_R}', 'android', 'b1_tok_${tag}', 'B1 Phone', '1.0', '16', TRUE, TRUE, TRUE)).id::TEXT,
      'c1_id', (public.create_circle_tx('${U_S1}', 'B1 Circle 1', 'Test', 'b1-c1-${tag}') ->> 'id'),
      'c2_id', (public.create_circle_tx('${U_S1}', 'B1 Circle 2', 'Test', 'b1-c2-${tag}') ->> 'id')
    )::TEXT;
  `, { db });
  const ids = parseJsonLine(res.stdout, "setupMainFixtures");
  psql(`
    INSERT INTO public.circle_members (circle_id, user_id, role) VALUES
      ('${ids.c1_id}', '${U_R}', 'member'),
      ('${ids.c2_id}', '${U_R}', 'member'),
      ('${ids.c1_id}', '${U_S2}', 'member');
    SELECT public.update_remote_alarm_settings_tx('${U_R}', TRUE, 20, 1, 7, FALSE, NULL, 'maths');
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S1}', TRUE, 20, 1, 7);
    SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 20, 1, 7);
  `, { db });
  return ids;
}

function createRemoteAlarm(senderId, circleId, offsetMinutes, label, idemKey, db = DB_MAIN) {
  const res = psql(`
    SELECT public.request_remote_alarm_tx(
      '${senderId}',
      '${U_R}',
      NOW() + INTERVAL '${offsetMinutes} minutes',
      'UTC',
      '${label}',
      ${circleId ? `'${circleId}'` : "NULL"},
      NULL,
      '${idemKey}',
      'hash_${idemKey}'
    )::TEXT;
  `, { db });
  return parseJsonLine(res.stdout, "createRemoteAlarm").alarm_id;
}

function fetchSenderPage(sessionOrDirect, senderId, args) {
  const sql = `
    SELECT public.list_sender_remote_alarms_page_tx(
      '${senderId}',
      '${args.mode}',
      ${args.limit ?? 50},
      ${args.cursorCreatedAt ? `'${args.cursorCreatedAt}'::TIMESTAMPTZ` : "NULL"},
      ${args.cursorId ? `'${args.cursorId}'::UUID` : "NULL"},
      ${args.windowLowXid ? `'${args.windowLowXid}'` : "NULL"},
      ${args.windowUpperXid ? `'${args.windowUpperXid}'` : "NULL"},
      ${args.cursorXid ? `'${args.cursorXid}'` : "NULL"}
    )::TEXT;
  `;
  if (sessionOrDirect === null) {
    return parseJsonLine(psql(sql).stdout, `list_sender_page(${args.mode})`);
  }
  return sessionOrDirect.q(sql).then((r) => {
    assert.equal(r.stderr, "", `list_sender_page stderr: ${r.stderr}`);
    return parseJsonLine(r.stdout, `list_sender_page(${args.mode})`);
  });
}

function runDb7Bootstrap() {
  psql(`DROP DATABASE IF EXISTS ${DB_ISOLATED} WITH (FORCE);`);
  psql(`CREATE DATABASE ${DB_ISOLATED};`);

  // Dump auth, storage, and extensions schemas cleanly without owner/privileges.
  const dump = spawnSync(
    "docker",
    [
      "exec",
      CONTAINER,
      "pg_dump",
      "-U",
      "postgres",
      "-d",
      DB_MAIN,
      "--schema-only",
      "--no-owner",
      "--no-privileges",
      "-n",
      "auth",
      "-n",
      "storage",
      "-n",
      "extensions",
    ],
    { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 },
  );
  if (dump.status !== 0) {
    throw new Error(`pg_dump bootstrap failed: ${dump.stderr}`);
  }
  // Ensure pgcrypto exists in extensions schema and supabase_realtime publication exists.
  const bootstrapSql = `
    CREATE SCHEMA IF NOT EXISTS extensions;
    CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA extensions;
    CREATE EXTENSION IF NOT EXISTS "uuid-ossp" WITH SCHEMA extensions;
    DO $$ BEGIN
      IF NOT EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'supabase_realtime') THEN
        CREATE PUBLICATION supabase_realtime;
      END IF;
    END $$;
  `;
  psql(bootstrapSql, { db: DB_ISOLATED });

  // Replay dumped auth/storage/extensions schema (allow harmless duplicate-schema/already-exists notices).
  const loadDump = spawnSync(
    "docker",
    ["exec", "-i", CONTAINER, "psql", "-U", "postgres", "-d", DB_ISOLATED, "-q"],
    { input: dump.stdout, encoding: "utf8", maxBuffer: 64 * 1024 * 1024 },
  );
  if (loadDump.status !== 0) {
    throw new Error(`Failed loading bootstrap schemas into ${DB_ISOLATED}: ${loadDump.stderr}`);
  }

  // Ensure helper auth.uid() & extensions in search_path work cleanly, then replay actual Migrations 001..007 verbatim.
  psql(`ALTER DATABASE ${DB_ISOLATED} SET search_path TO public, extensions;`, { db: DB_ISOLATED });
  const migrationFiles = fs
    .readdirSync(MIGRATIONS_DIR)
    .filter((f) => /^2026010100000[1-7]_.*\.sql$/.test(f))
    .sort();
  assert.equal(migrationFiles.length, 7, `Expected 7 pre-008 migrations, found ${migrationFiles.length}`);

  for (const file of migrationFiles) {
    const sql = fs.readFileSync(path.join(MIGRATIONS_DIR, file), "utf8");
    psql(sql, { db: DB_ISOLATED });
  }
}

async function main() {
  try {
    await cleanupMainDb();
    const { dev_id: devId, c1_id: c1Id, c2_id: c2Id } = setupMainFixtures();

    // ------------------------------------------------------------------------
    // DB-1: Reverse-XID commit order (X1 < X2, X1 commits after X2)
    // ------------------------------------------------------------------------
    await test("DB-1: Reverse-XID commit order preserves monotonic state_version (no double-increment)", async () => {
      const alarmId = createRemoteAlarm(U_S1, c1Id, 180, "DB1 ReverseXid", `db1_${RUN_TAG}`);
      const before = getAlarmRow(alarmId);
      assert.equal(Number(before.state_version), 1);

      const connTx = openSession(DB_MAIN);
      const connRead = openSession(DB_MAIN);
      try {
        // connTx writes alarm_permissions FIRST to acquire earlier XID X1 (holds uncommitted).
        const r1 = await connTx.q(`
          BEGIN;
          SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', FALSE, NULL, NULL, NULL) IS NOT NULL;
          SELECT pg_current_xact_id()::TEXT;
        `);
        assert.equal(r1.stderr, "", `connTx setup stderr: ${r1.stderr}`);
        const x1 = r1.stdout.split(/\r?\n/).filter(Boolean).pop();

        // connRead acquires later XID X2 > X1, confirms alarm scheduled (1 -> 2), and commits.
        const r2 = await connRead.q(`
          BEGIN;
          SELECT public.confirm_alarm_scheduled_tx('${alarmId}', '${U_R}', '${devId}', 'exact') IS NOT NULL;
          SELECT pg_current_xact_id()::TEXT;
          COMMIT;
        `);
        assert.equal(r2.stderr, "", `connRead confirm stderr: ${r2.stderr}`);
        const x2 = r2.stdout.split(/\r?\n/).filter(Boolean).pop();
        assert.ok(BigInt(x1) < BigInt(x2), `Expected X1 (${x1}) < X2 (${x2})`);

        const afterConfirm = getAlarmRow(alarmId);
        assert.equal(Number(afterConfirm.state_version), 2, "confirm_alarm_scheduled_tx must advance exact +1 (no double-increment)");
        assert.equal(afterConfirm.status, "scheduled");
        assert.equal(BigInt(afterConfirm.last_change_xid), BigInt(x2));

        // connTx now revokes S1's permission (updates alarm 2 -> 3) using its earlier X1 and commits.
        const r3 = await connTx.q(`
          SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S1}', FALSE, NULL, NULL, NULL) IS NOT NULL;
          COMMIT;
        `);
        assert.equal(r3.stderr, "", `connTx revoke stderr: ${r3.stderr}`);

        const afterRevoke = getAlarmRow(alarmId);
        assert.equal(afterRevoke.status, "cancel_requested");
        assert.equal(Number(afterRevoke.state_version), 3, "Revoke must advance exact 2 -> 3");
        assert.equal(BigInt(afterRevoke.last_change_xid), BigInt(x1), "last_change_xid must be X1");
        assert.ok(BigInt(afterRevoke.last_change_xid) < BigInt(afterConfirm.last_change_xid), "Reverse XID commit confirmed");
      } finally {
        await connTx.close();
        await connRead.close();
        psql(`SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S1}', TRUE, 20, 1, 7);`);
        psql(`SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 20, 1, 7);`);
      }
    });

    // ------------------------------------------------------------------------
    // DB-2: FK circle_id -> NULL (inactive reverse-XID, active +2, NULL control)
    // ------------------------------------------------------------------------
    await test("DB-2: FK circle_id -> NULL bumps inactive (+1, reverse-XID), active (+2), leaves NULL-circle untouched", async () => {
      const cDone = parseJsonLine(
        psql(`SELECT public.create_circle_tx('${U_S1}', 'DB2 Done', 'T', 'b1-db2-done-${RUN_TAG}')::TEXT;`).stdout,
        "cDone",
      ).id;
      const cAct = parseJsonLine(
        psql(`SELECT public.create_circle_tx('${U_S1}', 'DB2 Act', 'T', 'b1-db2-act-${RUN_TAG}')::TEXT;`).stdout,
        "cAct",
      ).id;
      psql(`
        INSERT INTO public.circle_members (circle_id, user_id, role) VALUES
          ('${cDone}', '${U_R}', 'member'),
          ('${cAct}', '${U_R}', 'member');
      `);

      const aDone = createRemoteAlarm(U_S1, cDone, 240, "DB2 Inactive", `db2_done_${RUN_TAG}`);
      const aAct = createRemoteAlarm(U_S1, cAct, 300, "DB2 Active", `db2_act_${RUN_TAG}`);
      const aNull = createRemoteAlarm(U_S1, null, 360, "DB2 NullCircle", `db2_null_${RUN_TAG}`);

      // Schedule aAct so it is active (v=2) and keep aDone at v=1 before reverse-XID test.
      psql(`SELECT public.confirm_alarm_scheduled_tx('${aAct}', '${U_R}', '${devId}', 'exact');`);
      const actBefore = getAlarmRow(aAct);
      const nullBefore = getAlarmRow(aNull);
      assert.equal(Number(actBefore.state_version), 2);
      assert.equal(actBefore.circle_id, cAct);
      assert.equal(nullBefore.circle_id, null);

      const connTx = openSession(DB_MAIN);
      const connRead = openSession(DB_MAIN);
      try {
        // connTx acquires X1 by updating a non-alarm row in a transaction BEFORE connRead completes aDone.
        const rX1 = await connTx.q(`
          BEGIN;
          UPDATE public.circles SET description = 'db2-lock' WHERE id = '${cDone}';
          SELECT pg_current_xact_id()::TEXT;
        `);
        assert.equal(rX1.stderr, "", rX1.stderr);
        const x1 = rX1.stdout.split(/\r?\n/).filter(Boolean).pop();

        // connRead acquires X2 > X1, marks aDone 'completed' (v: 1 -> 2), and commits.
        const rX2 = await connRead.q(`
          BEGIN;
          UPDATE public.alarms SET status = 'completed', state_version = state_version + 1 WHERE id = '${aDone}';
          SELECT pg_current_xact_id()::TEXT;
          COMMIT;
        `);
        assert.equal(rX2.stderr, "", rX2.stderr);
        const x2 = rX2.stdout.split(/\r?\n/).filter(Boolean).pop();
        assert.ok(BigInt(x1) < BigInt(x2), `Expected X1 (${x1}) < X2 (${x2})`);

        const doneBefore = getAlarmRow(aDone);
        assert.equal(Number(doneBefore.state_version), 2);
        assert.equal(doneBefore.circle_id, cDone);

        // connTx deletes cDone -> FK ON DELETE SET NULL updates aDone (v: 2 -> 3) with earlier X1.
        const rDel = await connTx.q(`
          DELETE FROM public.circles WHERE id = '${cDone}';
          COMMIT;
        `);
        assert.equal(rDel.stderr, "", rDel.stderr);

        const doneAfter = getAlarmRow(aDone);
        assert.equal(doneAfter.circle_id, null);
        assert.equal(doneAfter.status, "completed");
        assert.equal(Number(doneAfter.state_version), 3, "Inactive FK circle_id->NULL must bump exact +1");
        assert.equal(BigInt(doneAfter.last_change_xid), BigInt(x1), "FK update must stamp X1");
        assert.ok(BigInt(doneAfter.last_change_xid) < BigInt(doneBefore.last_change_xid), "FK reverse-XID commit confirmed");
        assert.notEqual(doneAfter.updated_at, doneBefore.updated_at, "updated_at must update on FK cascade");
      } finally {
        await connTx.close();
        await connRead.close();
      }

      // Now delete cAct (c1Id keeps U_S1 and U_R as shared Circle members, OR remove membership trigger fires cancel + FK).
      // Remove c1Id/c2Id membership only? Actually, let's ensure aAct triggers BOTH cancel_requested AND circle_id->NULL:
      // Delete all circles sharing (U_S1, U_R) EXCEPT verify cAct directly: if c1Id/c2Id remain, circle_members trigger sees shared circle.
      // Create isolated user pair or delete c1Id & c2Id? Even cleaner: remove c1Id/c2Id memberships for U_R temporarily? No, use dedicated circle delete with no other shared circle for U_S2!
      const cAct2 = parseJsonLine(
        psql(`SELECT public.create_circle_tx('${U_S2}', 'DB2 S2 Act', 'T', 'b1-db2-s2-${RUN_TAG}')::TEXT;`).stdout,
        "cAct2",
      ).id;
      psql(`
        DELETE FROM public.circle_members WHERE circle_id = '${c1Id}' AND user_id = '${U_S2}';
        INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${cAct2}', '${U_R}', 'member');
        SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 20, 1, 7);
      `);
      const aAct2 = createRemoteAlarm(U_S2, cAct2, 420, "DB2 Active Cancel+FK", `db2_act2_${RUN_TAG}`);
      psql(`SELECT public.confirm_alarm_scheduled_tx('${aAct2}', '${U_R}', '${devId}', 'exact');`);
      const act2Before = getAlarmRow(aAct2);
      assert.equal(Number(act2Before.state_version), 2);
      assert.equal(act2Before.status, "scheduled");

      psql(`DELETE FROM public.circles WHERE id = '${cAct2}';`);

      const act2After = getAlarmRow(aAct2);
      assert.equal(act2After.status, "cancel_requested");
      assert.equal(act2After.circle_id, null);
      assert.equal(Number(act2After.state_version), 4, "Active circle delete (cancel + FK) must advance exact v -> v+2");
      assert.ok(BigInt(act2After.last_change_xid) > BigInt(act2Before.last_change_xid));

      // Control alarm with circle_id IS NULL must remain completely untouched.
      const nullAfter = getAlarmRow(aNull);
      assert.equal(Number(nullAfter.state_version), Number(nullBefore.state_version));
      assert.equal(nullAfter.last_change_xid, nullBefore.last_change_xid);
      assert.equal(nullAfter.updated_at, nullBefore.updated_at);

      // Restore U_S2 membership/permission and remove cAct for cleanliness.
      psql(`
        DELETE FROM public.circles WHERE id = '${cAct}';
        INSERT INTO public.circle_members (circle_id, user_id, role) VALUES ('${c1Id}', '${U_S2}', 'member') ON CONFLICT DO NOTHING;
        SELECT public.upsert_alarm_permission_tx('${U_R}', '${U_S2}', TRUE, 20, 1, 7);
      `);
    });

    // ------------------------------------------------------------------------
    // DB-3: MVCC update commits before Phase 2 Page 1 -> captured by window
    // ------------------------------------------------------------------------
    await test("DB-3: MVCC update commits before Phase 2 Page 1 and is captured cleanly", async () => {
      const a1 = createRemoteAlarm(U_S1, c1Id, 480, "DB3 A1", `db3_a1_${RUN_TAG}`);
      const a2 = createRemoteAlarm(U_S1, c1Id, 540, "DB3 A2", `db3_a2_${RUN_TAG}`);
      assert.ok(a1 && a2);

      const connTx = openSession(DB_MAIN);
      const connRead = openSession(DB_MAIN);
      try {
        const rTx = await connTx.q(`
          BEGIN;
          UPDATE public.alarms SET label = 'DB3 Updated' WHERE id = '${a1}';
          SELECT pg_current_xact_id()::TEXT;
        `);
        assert.equal(rTx.stderr, "", rTx.stderr);
        const xTx = rTx.stdout.split(/\r?\n/).filter(Boolean).pop();

        // Phase 1 with limit=1 across multiple pages while connTx is UNCOMMITTED.
        const p1Page1 = await fetchSenderPage(connRead, U_S1, { mode: "base", limit: 1 });
        assert.ok(p1Page1.has_more, "Expected multi-page base scan with limit=1");
        const baseXmin = p1Page1.base_xmin;
        // Commit a later transaction X_other > X_tx during Phase 1 so latestCompletedXid >= X_other
        // and therefore p1_end_xmax = pg_snapshot_xmax() > X_tx at the final Phase 1 page.
        psql(`UPDATE public.alarms SET label = 'DB3 ConcurrentCommit' WHERE id = '${a2}';`);
        let p1EndXmax = null;
        let seenA1 = p1Page1.alarms.find((a) => a.alarm_id === a1) || null;
        let cur = p1Page1.next_cursor;
        let more = p1Page1.has_more;
        while (more) {
          const pg = await fetchSenderPage(connRead, U_S1, {
            mode: "base",
            limit: 1,
            cursorCreatedAt: cur.created_at,
            cursorId: cur.id,
          });
          if (!seenA1) seenA1 = pg.alarms.find((a) => a.alarm_id === a1) || null;
          more = pg.has_more;
          cur = pg.next_cursor;
          if (!more) p1EndXmax = pg.p1_end_xmax;
        }
        assert.ok(seenA1, "Phase 1 must observe existing alarm a1");
        assert.equal(Number(seenA1.state_version), 1, "Phase 1 must see pre-commit v=1");
        assert.ok(
          BigInt(baseXmin) <= BigInt(xTx) && BigInt(xTx) < BigInt(p1EndXmax),
          `Expected base_xmin (${baseXmin}) <= X_tx (${xTx}) < p1_end_xmax (${p1EndXmax})`,
        );

        // Commit BEFORE Phase 2 Page 1.
        const rCommit = await connTx.q(`COMMIT;`);
        assert.equal(rCommit.stderr, "", rCommit.stderr);

        const win1 = await fetchSenderPage(connRead, U_S1, {
          mode: "window",
          limit: 50,
          windowLowXid: baseXmin,
        });
        assert.ok(BigInt(win1.window_upper_xid) >= BigInt(p1EndXmax), "window_upper_xid must cover p1_end_xmax");
        const winA1 = win1.alarms.find((a) => a.alarm_id === a1);
        assert.ok(winA1, "Phase 2 window must return updated a1");
        assert.equal(Number(winA1.state_version), 2);
        assert.equal(winA1.label, "DB3 Updated");
        assert.equal(BigInt(winA1.last_change_xid), BigInt(xTx));
      } finally {
        await connTx.close();
        await connRead.close();
      }
    });

    // ------------------------------------------------------------------------
    // DB-4: MVCC update uncommitted at Phase 2 Page 1 -> incomplete coverage -> retry succeeds
    // ------------------------------------------------------------------------
    await test("DB-4: MVCC update uncommitted at Phase 2 Page 1 triggers incomplete coverage; retry succeeds", async () => {
      const a1 = createRemoteAlarm(U_S1, c1Id, 600, "DB4 A1", `db4_a1_${RUN_TAG}`);
      const a2 = createRemoteAlarm(U_S1, c1Id, 660, "DB4 A2", `db4_a2_${RUN_TAG}`);
      assert.ok(a1 && a2);

      const connTx = openSession(DB_MAIN);
      const connRead = openSession(DB_MAIN);
      try {
        const rTx = await connTx.q(`
          BEGIN;
          UPDATE public.alarms SET label = 'DB4 Updated' WHERE id = '${a1}';
          SELECT pg_current_xact_id()::TEXT;
        `);
        assert.equal(rTx.stderr, "", rTx.stderr);
        const xTx = rTx.stdout.split(/\r?\n/).filter(Boolean).pop();

        // Complete Phase 1 while connTx is uncommitted.
        const p1First = await fetchSenderPage(connRead, U_S1, { mode: "base", limit: 1 });
        const baseXmin = p1First.base_xmin;
        // Commit a later transaction X_other > X_tx during Phase 1 so latestCompletedXid >= X_other
        // and therefore p1_end_xmax = pg_snapshot_xmax() > X_tx at the final Phase 1 page.
        psql(`UPDATE public.alarms SET label = 'DB4 ConcurrentCommit' WHERE id = '${a2}';`);
        let p1EndXmax = null;
        let cur = p1First.next_cursor;
        let more = p1First.has_more;
        while (more) {
          const pg = await fetchSenderPage(connRead, U_S1, {
            mode: "base",
            limit: 1,
            cursorCreatedAt: cur.created_at,
            cursorId: cur.id,
          });
          more = pg.has_more;
          cur = pg.next_cursor;
          if (!more) p1EndXmax = pg.p1_end_xmax;
        }
        assert.ok(
          BigInt(baseXmin) <= BigInt(xTx) && BigInt(xTx) < BigInt(p1EndXmax),
          `Expected base_xmin (${baseXmin}) <= X_tx (${xTx}) < p1_end_xmax (${p1EndXmax})`,
        );

        // Phase 2 Page 1 while connTx is STILL UNCOMMITTED -> window_upper_xid <= X_tx < p1_end_xmax.
        const winIncomplete = await fetchSenderPage(connRead, U_S1, {
          mode: "window",
          limit: 1,
          windowLowXid: baseXmin,
        });
        assert.ok(
          BigInt(winIncomplete.window_upper_xid) <= BigInt(xTx) &&
          BigInt(winIncomplete.window_upper_xid) < BigInt(p1EndXmax),
          `Expected incomplete coverage window_upper_xid (${winIncomplete.window_upper_xid}) <= X_tx (${xTx}) < p1_end_xmax (${p1EndXmax})`,
        );

        // Now commit connTx and retry from Phase 1 Page 1 (cursor = null).
        const rCommit = await connTx.q(`COMMIT;`);
        assert.equal(rCommit.stderr, "", rCommit.stderr);

        const retryBase = await fetchSenderPage(connRead, U_S1, { mode: "base", limit: 50 });
        assert.equal(retryBase.has_more, false);
        const retryA1 = retryBase.alarms.find((a) => a.alarm_id === a1);
        assert.ok(retryA1);
        assert.equal(Number(retryA1.state_version), 2);
        assert.equal(retryA1.label, "DB4 Updated");
        assert.equal(BigInt(retryA1.last_change_xid), BigInt(xTx));

        const retryWin = await fetchSenderPage(connRead, U_S1, {
          mode: "window",
          limit: 50,
          windowLowXid: retryBase.base_xmin,
        });
        assert.ok(BigInt(retryWin.window_upper_xid) >= BigInt(retryBase.p1_end_xmax));
      } finally {
        await connTx.close();
        await connRead.close();
      }
    });

    // ------------------------------------------------------------------------
    // DB-5: Rollback leaves zero partial revision or XID changes
    // ------------------------------------------------------------------------
    await test("DB-5: Transaction rollback leaves zero partial revision or XID changes", async () => {
      const a1 = createRemoteAlarm(U_S1, c1Id, 720, "DB5 Rollback", `db5_${RUN_TAG}`);
      const before = getAlarmRow(a1);
      assert.equal(Number(before.state_version), 1);

      const connTx = openSession(DB_MAIN);
      const connRead = openSession(DB_MAIN);
      try {
        const r1 = await connTx.q(`
          BEGIN;
          UPDATE public.alarms SET label = 'DB5 RolledBack' WHERE id = '${a1}';
          SELECT state_version FROM public.alarms WHERE id = '${a1}';
        `);
        assert.equal(r1.stderr, "", r1.stderr);
        assert.equal(Number(r1.stdout.split(/\r?\n/).filter(Boolean).pop()), 2);

        const rRb = await connTx.q(`ROLLBACK;`);
        assert.equal(rRb.stderr, "", rRb.stderr);

        const afterRb = getAlarmRow(a1);
        assert.equal(Number(afterRb.state_version), 1);
        assert.equal(afterRb.last_change_xid, before.last_change_xid);
        assert.equal(afterRb.label, "DB5 Rollback");

        // Subsequent committed update advances cleanly 1 -> 2.
        await connRead.q(`UPDATE public.alarms SET label = 'DB5 Committed' WHERE id = '${a1}';`);
        const afterCommit = getAlarmRow(a1);
        assert.equal(Number(afterCommit.state_version), 2);
        assert.equal(afterCommit.label, "DB5 Committed");
        assert.ok(BigInt(afterCommit.last_change_xid) > BigInt(before.last_change_xid));
      } finally {
        await connTx.close();
        await connRead.close();
      }
    });

    // ------------------------------------------------------------------------
    // DB-6: INSERT forces 1; regression/skip UPDATEs forced to OLD+1; immutability preserved
    // ------------------------------------------------------------------------
    await test("DB-6: INSERT forces state_version=1; regression/skip forced to OLD+1; immutability enforced", async () => {
      const aIns = "73333333-4444-4333-8333-333333333301";
      psql(`
        INSERT INTO public.alarms (
          id, alarm_type, requested_by_user_id, recipient_user_id, circle_id,
          scheduled_at, timezone_id, label, confirmation_method, status,
          state_version, request_expires_at, target_device_id
        ) VALUES (
          '${aIns}', 'remote', '${U_S1}', '${U_R}', '${c1Id}',
          NOW() + INTERVAL '12 hours', 'UTC', 'DB6 Insert', 'maths', 'pending_device',
          99, NOW() + INTERVAL '15 minutes', '${devId}'
        );
      `);
      assert.equal(Number(getAlarmRow(aIns).state_version), 1, "INSERT must force state_version=1");

      // Advance 1 -> 2
      psql(`UPDATE public.alarms SET label = 'DB6 v2' WHERE id = '${aIns}';`);
      assert.equal(Number(getAlarmRow(aIns).state_version), 2);

      // Attempt regression to 1 -> must become 3
      psql(`UPDATE public.alarms SET state_version = 1 WHERE id = '${aIns}';`);
      assert.equal(Number(getAlarmRow(aIns).state_version), 3, "Regression attempt must become OLD+1 (3)");

      // Attempt skip to 999 -> must become 4
      psql(`UPDATE public.alarms SET state_version = 999 WHERE id = '${aIns}';`);
      assert.equal(Number(getAlarmRow(aIns).state_version), 4, "Skip attempt must become OLD+1 (4)");

      // Immutable recipient_user_id rejected
      const badRec = psql(`UPDATE public.alarms SET recipient_user_id = '${U_S2}' WHERE id = '${aIns}';`, { allowError: true });
      assert.notEqual(badRec.code, 0);
      assert.match(badRec.stderr, /ALARM_IMMUTABLE_COLUMN_MODIFIED/);

      // Immutable created_at rejected
      const badCreated = psql(`UPDATE public.alarms SET created_at = created_at - INTERVAL '1 day' WHERE id = '${aIns}';`, { allowError: true });
      assert.notEqual(badCreated.code, 0);
      assert.match(badCreated.stderr, /ALARM_IMMUTABLE_COLUMN_MODIFIED/);

      assert.equal(Number(getAlarmRow(aIns).state_version), 4, "Failed immutable UPDATEs must not change state_version");
    });

    // ------------------------------------------------------------------------
    // DB-7: Actual Migration 008 applied to isolated pre-008 database
    // ------------------------------------------------------------------------
    await test("DB-7: Actual Migration 008 atomicity & compatibility bump on isolated pre-008 DB", async () => {
      try {
        runDb7Bootstrap();
        const { dev_id: isoDev, c1_id: isoC1, c2_id: isoC2 } = setupMainFixtures(DB_ISOLATED, `db7_${RUN_TAG}`);

        // Seed R1 (v=1, circle_id=isoC1), R2 (completed with FK-nulled circle_id under PRE-008 trigger, v=2),
        // R3 (completed, circle_id=NULL, v=3), and personal alarm P1 (v=1).
        const r1Id = createRemoteAlarm(U_S1, isoC1, 180, "R1 Active", `db7_r1_${RUN_TAG}`, DB_ISOLATED);
        const r2Id = createRemoteAlarm(U_S1, isoC2, 240, "R2 HistoricalFK", `db7_r2_${RUN_TAG}`, DB_ISOLATED);
        const r3Id = createRemoteAlarm(U_S1, null, 300, "R3 Completed", `db7_r3_${RUN_TAG}`, DB_ISOLATED);
        const p1Id = "74444444-5555-4444-8444-444444444401";

        psql(`
          UPDATE public.alarms SET status = 'completed', state_version = state_version + 1 WHERE id = '${r2Id}';
          -- Under PRE-008 trigger, deleting isoC2 nulls circle_id WITHOUT bumping state_version!
          DELETE FROM public.circles WHERE id = '${isoC2}';
          UPDATE public.alarms SET status = 'completed', state_version = 3 WHERE id = '${r3Id}';
          INSERT INTO public.alarms (
            id, alarm_type, requested_by_user_id, recipient_user_id, circle_id,
            scheduled_at, timezone_id, label, confirmation_method, status, state_version,
            scheduled_device_id, device_scheduled_at
          ) VALUES (
            '${p1Id}', 'personal', '${U_R}', '${U_R}', NULL,
            NOW() + INTERVAL '6 hours', 'UTC', 'P1 Personal', 'maths', 'scheduled', 1,
            '${isoDev}', NOW()
          );
        `, { db: DB_ISOLATED });

        const preRemoteCount = Number(
          psql(`SELECT COUNT(*) FROM public.alarms WHERE alarm_type = 'remote';`, { db: DB_ISOLATED }).stdout,
        );
        assert.equal(preRemoteCount, 3, "Expected exactly 3 eligible pre-migration remote alarms");

        const preR1 = getAlarmRow(r1Id, DB_ISOLATED);
        const preR2 = getAlarmRow(r2Id, DB_ISOLATED);
        const preR3 = getAlarmRow(r3Id, DB_ISOLATED);
        const preP1 = getAlarmRow(p1Id, DB_ISOLATED);

        assert.equal(Number(preR1.state_version), 1);
        assert.equal(preR1.circle_id, isoC1);
        assert.equal(Number(preR2.state_version), 2, "Pre-008 FK cascade must leave R2 at v=2");
        assert.equal(preR2.circle_id, null);
        assert.equal(Number(preR3.state_version), 3);
        assert.equal(Number(preP1.state_version), 1);

        const migration008Sql = fs.readFileSync(
          path.join(MIGRATIONS_DIR, "20260101000008_stage6_monotonic_alarm_version.sql"),
          "utf8",
        );

        // Atomicity check: force rollback after actual Migration 008 executes inside a transaction.
        const rollbackRes = psql(`BEGIN;\n${migration008Sql}\nSELECT 1 / 0;\nCOMMIT;`, {
          db: DB_ISOLATED,
          allowError: true,
        });
        assert.notEqual(rollbackRes.code, 0, "Forced rollback transaction must fail");

        const fnAfterRollback = psql(
          `SELECT pg_get_functiondef('public.alarms_enforce_immutability_and_xid()'::regprocedure);`,
          { db: DB_ISOLATED },
        ).stdout;
        assert.doesNotMatch(fnAfterRollback, /OLD\.state_version\s*\+\s*1/, "Trigger must revert on rollback");
        assert.equal(Number(getAlarmRow(r1Id, DB_ISOLATED).state_version), 1);
        assert.equal(Number(getAlarmRow(r2Id, DB_ISOLATED).state_version), 2);
        assert.equal(Number(getAlarmRow(r3Id, DB_ISOLATED).state_version), 3);
        assert.equal(getAlarmRow(r1Id, DB_ISOLATED).last_change_xid, preR1.last_change_xid);
        assert.equal(getAlarmRow(r2Id, DB_ISOLATED).last_change_xid, preR2.last_change_xid);
        assert.equal(getAlarmRow(r3Id, DB_ISOLATED).last_change_xid, preR3.last_change_xid);

        // Now apply the ACTUAL Migration 008 file verbatim.
        psql(migration008Sql, { db: DB_ISOLATED });

        const fnAfterApply = psql(
          `SELECT pg_get_functiondef('public.alarms_enforce_immutability_and_xid()'::regprocedure);`,
          { db: DB_ISOLATED },
        ).stdout;
        assert.match(fnAfterApply, /NEW\.state_version\s*:=\s*1;/);
        assert.match(fnAfterApply, /NEW\.state_version\s*:=\s*OLD\.state_version\s*\+\s*1;/);

        const postR1 = getAlarmRow(r1Id, DB_ISOLATED);
        const postR2 = getAlarmRow(r2Id, DB_ISOLATED);
        const postR3 = getAlarmRow(r3Id, DB_ISOLATED);
        const postP1 = getAlarmRow(p1Id, DB_ISOLATED);

        // Exact +1 bump on every remote row (no double-increment).
        assert.equal(Number(postR1.state_version), 2);
        assert.equal(Number(postR2.state_version), 3);
        assert.equal(Number(postR3.state_version), 4);

        // All 3 remote rows share the single migration transaction XID strictly > pre-008 XIDs.
        assert.equal(postR1.last_change_xid, postR2.last_change_xid);
        assert.equal(postR2.last_change_xid, postR3.last_change_xid);
        assert.ok(BigInt(postR1.last_change_xid) > BigInt(preR1.last_change_xid));
        assert.ok(BigInt(postR2.last_change_xid) > BigInt(preR2.last_change_xid));
        assert.ok(BigInt(postR3.last_change_xid) > BigInt(preR3.last_change_xid));

        const bumpedCount = Number(
          psql(
            `SELECT COUNT(*) FROM public.alarms WHERE alarm_type = 'remote' AND last_change_xid = '${postR1.last_change_xid}'::xid8;`,
            { db: DB_ISOLATED },
          ).stdout,
        );
        assert.equal(bumpedCount, preRemoteCount, "Bumped count must equal eligible pre-migration remote count");

        // Personal alarm P1 completely unchanged.
        assert.equal(Number(postP1.state_version), 1);
        assert.equal(postP1.last_change_xid, preP1.last_change_xid);
        assert.equal(postP1.updated_at, preP1.updated_at);

        // Business fields preserved unchanged.
        for (const [pre, post] of [[preR1, postR1], [preR2, postR2], [preR3, postR3], [preP1, postP1]]) {
          assert.equal(post.circle_id, pre.circle_id);
          assert.equal(post.label, pre.label);
          assert.equal(post.status, pre.status);
          assert.equal(post.scheduled_at, pre.scheduled_at);
        }

        // Confirm isoDev exists (prevents unused-variable lint warnings).
        assert.ok(isoDev);
      } finally {
        psql(`DROP DATABASE IF EXISTS ${DB_ISOLATED} WITH (FORCE);`);
      }
    });
  } finally {
    await cleanupMainDb();
  }

  console.log(`\nSUMMARY: passed=${passed} failed=${failed}`);
  if (failed > 0) process.exit(1);
}

main().catch((err) => {
  console.error("FATAL:", err);
  process.exit(1);
});
