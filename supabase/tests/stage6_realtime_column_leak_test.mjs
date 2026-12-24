/**
 * Uplift Stage 6 — Subphase 2.E: Realtime Fail-Closed Hardening Regression Test
 *
 * Verifies Migration 005 removed `public.alarms` from `supabase_realtime` and
 * reverted its replica identity to `DEFAULT` ('d'), preserving all 35 columns,
 * 22 authenticated column-level SELECT grants, 0 anon grants, RLS policy, and
 * Stage 4 publication tables.
 *
 * Retries the previously confirmed live outsider DELETE filter exploit
 * (`label=eq.TopSecretWake`) plus INSERT/UPDATE/DELETE across sender, recipient,
 * outsider, and anon WebSocket clients — asserting ZERO `postgres_changes` events.
 * Cleans up all ephemeral test users and rows in `finally` (no DB reset).
 */

import assert from "node:assert/strict";
import { execSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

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

function queryPg(sql) {
  return execSync(
    `docker exec -i supabase_db_uplift-local psql -U postgres -d postgres -tA -v ON_ERROR_STOP=1`,
    { input: sql, encoding: "utf8" },
  ).trim();
}

async function main() {
  let passed = 0;
  const { url, anonKey, serviceKey } = loadLocalEnv();

  // 1. Publication & replica identity catalog checks.
  const pubTables = queryPg(
    `SELECT tablename FROM pg_publication_tables WHERE pubname = 'supabase_realtime' AND schemaname = 'public' ORDER BY tablename;`,
  )
    .split(/\r?\n/)
    .filter(Boolean);
  assert.ok(!pubTables.includes("alarms"), `public.alarms must be absent from supabase_realtime, got: ${pubTables.join(",")}`);
  assert.deepEqual(
    pubTables,
    ["circle_activities", "circle_invites", "circle_members", "circles"],
    `Stage 4 publication members must be unchanged, got: ${pubTables.join(",")}`,
  );
  console.log("PASS 1: public.alarms removed from supabase_realtime; Stage 4 publication tables intact");
  passed++;

  const replIdent = queryPg(`SELECT relreplident FROM pg_class WHERE oid = 'public.alarms'::regclass;`);
  assert.equal(replIdent, "d", `expected relreplident='d' (DEFAULT), got '${replIdent}'`);
  console.log("PASS 2: public.alarms REPLICA IDENTITY is DEFAULT ('d')");
  passed++;

  // 2. Column count, grants & RLS policy preservation checks.
  const colCount = Number(queryPg(`SELECT count(*) FROM information_schema.columns WHERE table_schema='public' AND table_name='alarms';`));
  assert.equal(colCount, 35, `expected 35 columns on public.alarms, got ${colCount}`);

  const authColCount = Number(queryPg(
    `SELECT count(*) FROM information_schema.column_privileges WHERE table_schema='public' AND table_name='alarms' AND grantee='authenticated' AND privilege_type='SELECT';`,
  ));
  assert.equal(authColCount, 22, `expected 22 authenticated SELECT column grants, got ${authColCount}`);

  const anonColCount = Number(queryPg(
    `SELECT count(*) FROM information_schema.column_privileges WHERE table_schema='public' AND table_name='alarms' AND grantee='anon';`,
  ));
  assert.equal(anonColCount, 0, `expected 0 anon grants on public.alarms, got ${anonColCount}`);

  const policies = queryPg(`SELECT policyname FROM pg_policies WHERE schemaname='public' AND tablename='alarms';`);
  assert.equal(policies, "alarm_participants_read");
  const rlsState = queryPg(`SELECT relrowsecurity FROM pg_class WHERE oid='public.alarms'::regclass;`);
  assert.equal(rlsState, "t");
  console.log("PASS 3: All 35 columns, 22 auth SELECT grants, 0 anon grants, and RLS policy intact");
  passed++;

  // 3. Live WebSocket probe across sender, recipient, outsider, outsider DELETE-filter exploit, and anon.
  const dockerUrl = url
    .replace("127.0.0.1", "host.docker.internal")
    .replace("localhost", "host.docker.internal");
  const tag = `${Date.now()}_${Math.floor(Math.random() * 10000)}`;
  const tmpScript = path.join(os.tmpdir(), `uplift_rt_leak_test_${tag}.ts`);

  const denoProbe = `
import { createClient } from "npm:@supabase/supabase-js@2";

const URL = Deno.env.get("PROBE_URL")!;
const ANON = Deno.env.get("PROBE_ANON")!;
const SVC = Deno.env.get("PROBE_SVC")!;
const tag = "${tag}";

const svc = createClient(URL, SVC, { auth: { autoRefreshToken: false, persistSession: false } });
const userIds: string[] = [];
const circleIds: string[] = [];
const alarmIds: string[] = [];
const clients: Array<ReturnType<typeof createClient>> = [];
const unexpectedDrops: Array<{ channel: string; status: string }> = [];
let cleaningUp = false;

async function makeUser(label: string) {
  const email = \`s62e_rt_\${label}_\${tag}@example.test\`;
  const password = "TestPass123!";
  const { data: u, error } = await svc.auth.admin.createUser({
    email,
    password,
    email_confirm: true,
    user_metadata: { display_name: \`RT \${label}\` },
  });
  if (error || !u.user) throw new Error(\`createUser \${label}: \${error?.message}\`);
  userIds.push(u.user.id);

  const client = createClient(URL, ANON, { auth: { autoRefreshToken: false, persistSession: false } });
  const { data: sess, error: sErr } = await client.auth.signInWithPassword({ email, password });
  if (sErr || !sess.session) throw new Error(\`signIn \${label}: \${sErr?.message}\`);
  client.realtime.setAuth(sess.session.access_token);
  clients.push(client);
  return { id: u.user.id, client };
}

interface SubscribeOpts {
  schema?: string;
  table?: string;
  event: "INSERT" | "UPDATE" | "DELETE" | "*";
  filter?: string;
  onEvent?: (payload: Record<string, unknown>) => void;
}

function subscribe(label: string, client: ReturnType<typeof createClient>, opts: SubscribeOpts) {
  const received: Array<{ eventType: string; id: unknown; description: unknown; errors: unknown }> = [];
  let initialSettled = false;
  let timerId: number | undefined;

  const ready = new Promise<string>((resolve) => {
    const settle = (status: string) => {
      if (!initialSettled) {
        initialSettled = true;
        if (timerId !== undefined) clearTimeout(timerId);
        resolve(status);
      } else if (!cleaningUp && (status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED")) {
        unexpectedDrops.push({ channel: label, status });
      }
    };

    const cfg: Record<string, string> = {
      event: opts.event,
      schema: opts.schema ?? "public",
      table: opts.table ?? "alarms",
    };
    if (opts.filter) cfg.filter = opts.filter;

    client
      .channel(\`rt-hard-\${label}-\${tag}\`)
      // deno-lint-ignore no-explicit-any
      .on("postgres_changes", cfg as any, (payload: Record<string, unknown>) => {
        const rec = (payload.new ?? {}) as Record<string, unknown>;
        const old = (payload.old ?? {}) as Record<string, unknown>;
        received.push({
          eventType: String(payload.eventType),
          id: rec.id ?? old.id ?? null,
          description: rec.description ?? null,
          errors: payload.errors ?? null,
        });
        if (opts.onEvent) opts.onEvent(payload);
      })
      .subscribe((status) => {
        if (status === "SUBSCRIBED" || status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED") {
          settle(status);
        }
      });

    timerId = setTimeout(() => settle("TIMEOUT"), 8000);
  });

  return { received, ready };
}

const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));

try {
  const sender = await makeUser("sender");
  const recip = await makeUser("recip");
  const outsider = await makeUser("outsider");
  const anon = createClient(URL, ANON, { auth: { autoRefreshToken: false, persistSession: false } });
  clients.push(anon);

  await svc.from("remote_alarm_settings").update({ daily_limit: 10, minimum_interval_minutes: 0, max_days_ahead: 14 }).eq("user_id", recip.id);
  const { data: dev1, error: d1Err } = await svc.rpc("upsert_device_registration", {
    p_user_id: recip.id, p_platform: "android", p_fcm_token: \`s62e_rt_d1_\${tag}\`,
    p_device_name: "D1", p_is_primary_alarm_device: true, p_notifications_enabled: true, p_exact_alarm_available: true,
  });
  if (d1Err || !dev1) throw new Error(\`dev1: \${d1Err?.message}\`);
  const { data: dev2, error: d2Err } = await svc.rpc("upsert_device_registration", {
    p_user_id: recip.id, p_platform: "android", p_fcm_token: \`s62e_rt_d2_\${tag}\`,
    p_device_name: "D2", p_is_primary_alarm_device: false, p_notifications_enabled: true, p_exact_alarm_available: true,
  });
  if (d2Err || !dev2) throw new Error(\`dev2: \${d2Err?.message}\`);
  const { data: circle, error: cErr } = await svc.rpc("create_circle_tx", {
    p_owner_id: recip.id, p_name: \`RT \${tag}\`, p_description: "test", p_idempotency_key: \`s62e-rt-c-\${tag}\`,
  });
  if (cErr || !circle) throw new Error(\`circle: \${cErr?.message}\`);
  circleIds.push(circle.id);
  const { error: mErr } = await svc.from("circle_members").insert({ circle_id: circle.id, user_id: sender.id, role: "member" });
  if (mErr) throw mErr;
  const { error: pErr } = await svc.rpc("upsert_alarm_permission_tx", { p_recipient_id: recip.id, p_sender_id: sender.id, p_enabled: true });
  if (pErr) throw pErr;

  // Positive control signal on existing published Stage 4 table public.circles.
  let controlTargetDesc = "";
  let resolveControlEvent: ((val: { delivered: boolean; matchedCircleId: string | null; updatedDescription: string | null; latencyMs: number }) => void) | null = null;
  let controlTimerId: number | undefined;
  let controlMutationStartedAt = 0;

  function expectControlUpdate(desc: string, timeoutMs: number) {
    controlTargetDesc = desc;
    controlMutationStartedAt = performance.now();
    return new Promise<{ delivered: boolean; matchedCircleId: string | null; updatedDescription: string | null; latencyMs: number }>((resolve) => {
      let settled = false;
      resolveControlEvent = (val) => {
        if (!settled) {
          settled = true;
          if (controlTimerId !== undefined) clearTimeout(controlTimerId);
          resolveControlEvent = null;
          resolve(val);
        }
      };
      controlTimerId = setTimeout(() => {
        resolveControlEvent?.({
          delivered: false,
          matchedCircleId: null,
          updatedDescription: null,
          latencyMs: Math.round(performance.now() - controlMutationStartedAt),
        });
      }, timeoutMs);
    });
  }

  // Attempt subscriptions across all 5 alarm channels + the published circles positive control.
  const subSender = subscribe("sender", sender.client, { event: "*" });
  const subRecip = subscribe("recip", recip.client, { event: "*" });
  const subOutsider = subscribe("outsider", outsider.client, { event: "*" });
  const subOutsiderExploit = subscribe("outsider-exploit", outsider.client, { event: "DELETE", filter: "label=eq.TopSecretWake" });
  const subAnon = subscribe("anon", anon, { event: "*" });
  const subControlCircles = subscribe("control-circles", recip.client, {
    schema: "public",
    table: "circles",
    event: "UPDATE",
    filter: \`id=eq.\${circle.id}\`,
    onEvent: (payload) => {
      const rec = (payload.new ?? {}) as Record<string, unknown>;
      const desc = rec.description !== undefined && rec.description !== null ? String(rec.description) : null;
      if (String(rec.id) === circle.id && desc === controlTargetDesc && resolveControlEvent) {
        resolveControlEvent({
          delivered: true,
          matchedCircleId: String(rec.id),
          updatedDescription: desc,
          latencyMs: Math.round(performance.now() - controlMutationStartedAt),
        });
      }
    },
  });

  const statuses = {
    sender: await subSender.ready,
    recip: await subRecip.ready,
    outsider: await subOutsider.ready,
    outsiderExploit: await subOutsiderExploit.ready,
    anon: await subAnon.ready,
    controlCircles: await subControlCircles.ready,
  };

  const subscriptionsHealthy = Object.values(statuses).every((s) => s === "SUBSCRIBED");
  if (!subscriptionsHealthy) {
    console.log(JSON.stringify({
      subscriptionsHealthy: false,
      statuses,
      unexpectedDrops,
    }));
  } else {
    // Phase A (pre-alarm control): confirm cainophile WAL replication is actively flowing
    // BEFORE executing any public.alarms mutations (Supabase Realtime returns SUBSCRIBED
    // asynchronously while its postgres_changes replication slot attaches).
    let preControl = { delivered: false, matchedCircleId: null as string | null, updatedDescription: null as string | null, latencyMs: 0, attempts: 0 };
    for (let attempt = 1; attempt <= 6; attempt++) {
      const warmupDesc = \`rt-control-pre-\${attempt}-\${tag}\`;
      const waitP = expectControlUpdate(warmupDesc, 2500);
      const { error: wErr } = await svc.from("circles").update({ description: warmupDesc }).eq("id", circle.id);
      if (wErr) throw new Error(\`pre-control circle update \${attempt}: \${wErr.message}\`);
      const res = await waitP;
      preControl = { ...res, attempts: attempt };
      if (res.delivered) break;
    }

    // Execute & DB-verify REAL INSERT mutation on public.alarms.
    const { data: a1, error: a1Err } = await svc.rpc("request_remote_alarm_tx", {
      p_sender_id: sender.id, p_recipient_id: recip.id,
      p_scheduled_at: new Date(Date.now() + 120 * 60_000).toISOString(),
      p_timezone_id: "UTC", p_label: "TopSecretWake", p_circle_id: circle.id,
      p_repeat_rule: null, p_idempotency_key: \`s62e-rt-a1-\${tag}\`, p_request_hash: "h1",
    });
    if (a1Err || !a1?.alarm_id) throw new Error(\`insert alarm: \${a1Err?.message}\`);
    alarmIds.push(a1.alarm_id);

    const { data: insertedRow, error: insReadErr } = await svc
      .from("alarms")
      .select("id, status, label")
      .eq("id", a1.alarm_id)
      .single();
    if (insReadErr || !insertedRow) throw new Error(\`verify inserted alarm: \${insReadErr?.message}\`);
    if (insertedRow.status !== "pending_device" || insertedRow.label !== "TopSecretWake") {
      throw new Error(\`unexpected inserted alarm state: \${JSON.stringify(insertedRow)}\`);
    }

    // Execute & DB-verify REAL UPDATE mutations on public.alarms.
    const { data: cf, error: cfErr } = await svc.rpc("confirm_alarm_scheduled_tx", {
      p_alarm_id: a1.alarm_id, p_recipient_id: recip.id, p_device_id: dev1.id, p_precision: "exact",
    });
    if (cfErr || cf?.outcome !== "scheduled") throw new Error(\`confirm: \${cfErr?.message}\`);

    const { error: migErr } = await svc.rpc("set_primary_device_and_start_migration_tx", {
      p_user_id: recip.id, p_new_primary_device_id: dev2.id,
    });
    if (migErr) throw migErr;

    const { error: blkErr } = await svc.from("user_blocks").insert({ blocker_user_id: recip.id, blocked_user_id: sender.id });
    if (blkErr) throw blkErr;

    const { data: updatedRow, error: updReadErr } = await svc
      .from("alarms")
      .select("id, status, cancel_reason, state_version")
      .eq("id", a1.alarm_id)
      .single();
    if (updReadErr || !updatedRow) throw new Error(\`verify updated alarm: \${updReadErr?.message}\`);
    if (
      updatedRow.status !== "cancel_requested" ||
      updatedRow.cancel_reason !== "user_blocked" ||
      Number(updatedRow.state_version) < 3
    ) {
      throw new Error(\`unexpected updated alarm state: \${JSON.stringify(updatedRow)}\`);
    }

    // Execute & DB-verify REAL DELETE mutation on public.alarms.
    const { data: delRows, error: delErr } = await svc.from("alarms").delete().eq("id", a1.alarm_id).select("id");
    if (delErr || !delRows || delRows.length !== 1) throw new Error(\`delete alarm: \${delErr?.message ?? "0 rows"}\`);

    const { data: remainingRows, error: remErr } = await svc.from("alarms").select("id").eq("id", a1.alarm_id);
    if (remErr) throw new Error(\`verify delete alarm: \${remErr.message}\`);

    // Phase B (post-alarm control): verify WAL replication remained live AFTER all alarm mutations.
    const expectedControlDesc = \`rt-control-post-\${tag}\`;
    const postWait = expectControlUpdate(expectedControlDesc, 8000);
    const { data: ctrlRow, error: ctrlErr } = await svc
      .from("circles")
      .update({ description: expectedControlDesc })
      .eq("id", circle.id)
      .select("id, description")
      .single();
    if (ctrlErr || !ctrlRow) throw new Error(\`update control circle: \${ctrlErr?.message}\`);

    const controlResult = await postWait;

    // Brief settle window after post-control event arrives to catch any delayed alarm events.
    await wait(500);

    console.log(JSON.stringify({
      subscriptionsHealthy: true,
      statuses,
      unexpectedDrops,
      mutationsVerified: {
        insertedId: insertedRow.id,
        insertedStatus: insertedRow.status,
        insertedLabel: insertedRow.label,
        confirmedOutcome: cf.outcome,
        updatedStatus: updatedRow.status,
        updatedCancelReason: updatedRow.cancel_reason,
        updatedStateVersion: updatedRow.state_version,
        deletedCount: delRows.length,
        remainingAfterDelete: remainingRows ? remainingRows.length : -1,
      },
      preControl,
      control: {
        circleId: circle.id,
        expectedDescription: expectedControlDesc,
        dbUpdatedDescription: ctrlRow.description,
        delivered: controlResult.delivered,
        eventCount: subControlCircles.received.length,
        matchedCircleId: controlResult.matchedCircleId,
        updatedDescription: controlResult.updatedDescription,
        latencyMs: controlResult.latencyMs,
      },
      counts: {
        sender: subSender.received.length,
        recip: subRecip.received.length,
        outsider: subOutsider.received.length,
        outsiderExploit: subOutsiderExploit.received.length,
        anon: subAnon.received.length,
      },
    }));
  }
} finally {
  cleaningUp = true;
  for (const c of clients) {
    try { await c.removeAllChannels(); } catch { /* ignore */ }
  }
  for (const uid of userIds) {
    await svc.from("security_audit_events").delete().or(\`actor_user_id.eq.\${uid},target_user_id.eq.\${uid}\`);
  }
  for (const aid of alarmIds) {
    await svc.from("alarms").delete().eq("id", aid);
  }
  for (const uid of userIds) {
    await svc.from("alarms").delete().or(\`recipient_user_id.eq.\${uid},requested_by_user_id.eq.\${uid}\`);
  }
  for (const cid of circleIds) {
    await svc.from("circles").delete().eq("id", cid);
  }
  for (const uid of userIds) {
    await svc.from("devices").delete().eq("user_id", uid);
  }
  for (const uid of userIds) {
    await svc.auth.admin.deleteUser(uid);
  }
}
`;

  fs.writeFileSync(tmpScript, denoProbe, "utf8");
  try {
    const out = execSync(
      `docker run --rm --add-host=host.docker.internal:host-gateway ` +
      `-v "${tmpScript}:/probe.ts:ro" ` +
      `-e PROBE_URL="${dockerUrl}" -e PROBE_ANON="${anonKey}" -e PROBE_SVC="${serviceKey}" ` +
      `denoland/deno:alpine-2.1.4 deno run --allow-env --allow-net /probe.ts`,
      { encoding: "utf8" },
    );
    const jsonLine = out.trim().split(/\r?\n/).filter((l) => l.startsWith("{")).pop();
    assert.ok(jsonLine, `Missing JSON probe output: ${out}`);
    const result = JSON.parse(jsonLine);

    console.log(`SUBSCRIPTION STATUSES: ${JSON.stringify(result.statuses)}`);
    const expectedChannels = ["sender", "recip", "outsider", "outsiderExploit", "anon", "controlCircles"];
    for (const key of expectedChannels) {
      assert.equal(
        result.statuses?.[key],
        "SUBSCRIBED",
        `Realtime channel '${key}' failed to reach SUBSCRIBED (got '${result.statuses?.[key]}'); zero alarm events cannot be treated as PASS`,
      );
    }
    assert.equal(result.subscriptionsHealthy, true, "All Realtime subscriptions must be healthy");
    assert.deepEqual(
      result.unexpectedDrops,
      [],
      `Unexpected mid-test Realtime channel drops: ${JSON.stringify(result.unexpectedDrops)}`,
    );

    assert.equal(result.mutationsVerified.insertedStatus, "pending_device", "INSERT mutation status must be verified in DB");
    assert.equal(result.mutationsVerified.insertedLabel, "TopSecretWake", "INSERT mutation label must be verified in DB");
    assert.equal(result.mutationsVerified.updatedStatus, "cancel_requested", "UPDATE mutation status must be verified in DB");
    assert.equal(result.mutationsVerified.updatedCancelReason, "user_blocked", "UPDATE mutation cancel_reason must be verified in DB");
    assert.ok(Number(result.mutationsVerified.updatedStateVersion) >= 3, "UPDATE mutation state_version must have advanced");
    assert.equal(result.mutationsVerified.deletedCount, 1, "DELETE mutation must have deleted exactly 1 row");
    assert.equal(result.mutationsVerified.remainingAfterDelete, 0, "Deleted alarm row must no longer exist in DB");

    assert.equal(result.preControl?.delivered, true, `Pre-alarm positive control UPDATE on public.circles was not delivered: ${JSON.stringify(result.preControl)}`);
    assert.equal(result.control.delivered, true, `Post-alarm positive control UPDATE on public.circles was not delivered within timeout: ${JSON.stringify(result.control)}`);
    assert.ok(result.control.eventCount >= 2, `Expected >= 2 control events (pre + post) on public.circles, got ${result.control.eventCount}`);
    assert.equal(result.control.matchedCircleId, result.control.circleId, "Positive control event must match updated circle ID");
    assert.equal(
      result.control.updatedDescription,
      result.control.expectedDescription,
      "Positive control event description must match updated value",
    );

    assert.equal(result.counts.sender, 0, `sender received ${result.counts.sender} events`);
    assert.equal(result.counts.recip, 0, `recip received ${result.counts.recip} events`);
    assert.equal(result.counts.outsider, 0, `outsider received ${result.counts.outsider} events`);
    assert.equal(result.counts.outsiderExploit, 0, `outsider DELETE label=eq.TopSecretWake exploit received ${result.counts.outsiderExploit} hits`);
    assert.equal(result.counts.anon, 0, `anon received ${result.counts.anon} events`);

    console.log(
      `PASS 4: All 6 Realtime channels SUBSCRIBED with 0 drops; positive control public.circles UPDATE delivered ` +
      `pre (attempt=${result.preControl.attempts}, latencyMs=${result.preControl.latencyMs}) & post ` +
      `(events=${result.control.eventCount}, latencyMs=${result.control.latencyMs}); DB-verified INSERT/UPDATE/DELETE produced 0 alarm events`,
    );
    passed++;
  } finally {
    try { fs.unlinkSync(tmpScript); } catch { /* ignore */ }
    const leftoverUsers = Number(queryPg(`SELECT count(*) FROM auth.users WHERE email LIKE 's62e_rt_%_${tag}@example.test';`));
    const leftoverCircles = Number(queryPg(`SELECT count(*) FROM public.circles WHERE name = 'RT ${tag}';`));
    assert.equal(leftoverUsers, 0, `Cleanup left ${leftoverUsers} ephemeral auth.users rows`);
    assert.equal(leftoverCircles, 0, `Cleanup left ${leftoverCircles} ephemeral circles rows`);
    console.log(`CLEANUP: verified 0 leftover ephemeral auth.users and 0 leftover circles (tag=${tag})`);
  }

  console.log(`ALL ${passed}/4 STAGE 6 SUBPHASE 2.E.1 REALTIME HARDENING TESTS PASSED`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
